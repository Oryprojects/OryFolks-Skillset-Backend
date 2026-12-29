package com.oryfolks.certify.controller;

import com.oryfolks.certify.service.impl.S3StorageService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

@RestController
@RequestMapping("/api/media")
public class MediaController {

    @Autowired(required = false)
    private S3StorageService s3StorageService;

    @Value("${app.storage.local.upload-dir:uploads}")
    private String localUploadDir;

    @Value("${app.storage.s3.endpoint:http://49.205.66.47:9000}")
    private String s3Endpoint;

    @Value("${app.storage.s3.bucket-name:lms-advancements}")
    private String s3BucketName;

    @GetMapping("/**")
    public ResponseEntity<StreamingResponseBody> streamMedia(
            HttpServletRequest request,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {

        String path = request.getRequestURI();
        int mediaIndex = path.indexOf("/api/media/");
        String rawKey = mediaIndex != -1 ? path.substring(mediaIndex + 11) : path;
        String key;
        try {
            key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
        } catch (Exception e) {
            key = rawKey;
        }
        while (key.startsWith("/")) {
            key = key.substring(1);
        }

        Set<String> knownBuckets = new LinkedHashSet<>(List.of("lms-advancements", "certify", "lms-videos", "exam-recordings"));
        if (s3BucketName != null && !s3BucketName.isBlank()) {
            knownBuckets.add(s3BucketName.trim());
        }
        if (s3StorageService != null) {
            knownBuckets.addAll(s3StorageService.listBucketNames());
        }

        String initialBucket = (s3BucketName != null && !s3BucketName.isBlank()) ? s3BucketName.trim() : "lms-advancements";
        String s3Key = key;
        boolean matchedBucketPrefix = false;
        for (String kb : knownBuckets) {
            if (s3Key.startsWith(kb + "/")) {
                initialBucket = kb;
                s3Key = s3Key.substring(kb.length() + 1);
                matchedBucketPrefix = true;
                break;
            }
        }
        // Handle unknown bucket prefix before standard media folders, e.g. <old-bucket>/recordings/file.webm
        if (!matchedBucketPrefix) {
            for (String folder : List.of("/recordings/", "/snapshots/", "/integrity-violations/")) {
                int folderIdx = s3Key.indexOf(folder);
                if (folderIdx > 0) {
                    String prefixSegment = s3Key.substring(0, folderIdx);
                    if (!prefixSegment.contains("/") && !"uploads".equalsIgnoreCase(prefixSegment) && !"api".equalsIgnoreCase(prefixSegment)) {
                        initialBucket = prefixSegment;
                        s3Key = s3Key.substring(folderIdx + 1);
                        break;
                    }
                }
            }
        }
        if (s3Key.startsWith("uploads/")) {
            s3Key = s3Key.substring(8);
        }

        List<String> bucketsToTry = new ArrayList<>();
        bucketsToTry.add(initialBucket);
        for (String kb : knownBuckets) {
            if (!bucketsToTry.contains(kb)) {
                bucketsToTry.add(kb);
            }
        }

        // Candidate object keys to support legacy prefix conventions (recordings/x.webm, uploads/recordings/x.webm, x.webm)
        Set<String> keysSet = new LinkedHashSet<>();
        if (!s3Key.isBlank()) {
            keysSet.add(s3Key);
            if (!s3Key.startsWith("uploads/")) {
                keysSet.add("uploads/" + s3Key);
            }
            int lastSlash = s3Key.lastIndexOf('/');
            if (lastSlash != -1 && lastSlash + 1 < s3Key.length()) {
                keysSet.add(s3Key.substring(lastSlash + 1));
            }
        }
        List<String> keysToTry = new ArrayList<>(keysSet);

        StringBuilder debugLog = new StringBuilder();

        // 1. Try S3 / MinIO storage across candidate buckets & key variants via AWS SDK
        if (s3StorageService != null) {
            for (String targetBucket : bucketsToTry) {
                for (String candidateKey : keysToTry) {
                    try {
                        ResponseInputStream<GetObjectResponse> s3Stream = s3StorageService.getObject(targetBucket, candidateKey, rangeHeader);
                        return buildS3StreamResponse(s3Stream, candidateKey, rangeHeader);
                    } catch (Exception e) {
                        debugLog.append("sdk_err_").append(targetBucket).append("=").append(e.getClass().getSimpleName()).append("; ");
                    }
                }
            }
            // Also check configured public endpoint if active endpoint resolved to a separate internal MinIO host
            for (String targetBucket : bucketsToTry) {
                for (String candidateKey : keysToTry) {
                    try {
                        ResponseInputStream<GetObjectResponse> s3Stream = s3StorageService.getObjectFromConfiguredEndpoint(targetBucket, candidateKey, rangeHeader);
                        if (s3Stream != null) {
                            return buildS3StreamResponse(s3Stream, candidateKey, rangeHeader);
                        }
                    } catch (Exception e) {
                        debugLog.append("cfg_sdk_err_").append(targetBucket).append("=").append(e.getClass().getSimpleName()).append("; ");
                    }
                }
            }
        } else {
            debugLog.append("s3StorageService_null; ");
        }

        // 2. Direct HTTP streaming fallback across both active and configured MinIO endpoints
        Set<String> endpointsToTry = new LinkedHashSet<>();
        String activeEp = (s3StorageService != null) ? s3StorageService.getActiveEndpoint() : null;
        if (activeEp != null && !activeEp.isBlank()) {
            endpointsToTry.add(trimTrailingSlash(activeEp));
        }
        if (s3Endpoint != null && !s3Endpoint.isBlank()) {
            endpointsToTry.add(trimTrailingSlash(s3Endpoint));
        }
        if (endpointsToTry.isEmpty()) {
            endpointsToTry.add("http://49.205.66.47:9000");
        }

        for (String baseEndpoint : endpointsToTry) {
            boolean endpointUnreachable = false;
            for (String targetBucket : bucketsToTry) {
                if (endpointUnreachable) break;
                for (String candidateKey : keysToTry) {
                    try {
                        String encodedKey = encodePathSegments(candidateKey);
                        java.net.URL url = new java.net.URI(baseEndpoint + "/" + targetBucket + "/" + encodedKey).toURL();
                        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
                        conn.setRequestMethod("GET");
                        conn.setConnectTimeout(2500);
                        conn.setReadTimeout(60000);
                        if (rangeHeader != null && !rangeHeader.isBlank()) {
                            conn.setRequestProperty(HttpHeaders.RANGE, rangeHeader);
                        }

                        int responseCode = conn.getResponseCode();
                        if (responseCode == 200 || responseCode == 206) {
                            HttpHeaders headers = new HttpHeaders();
                            String ct = conn.getContentType();
                            if (ct == null || ct.isBlank() || "binary/octet-stream".equals(ct)) {
                                ct = inferContentType(candidateKey);
                            }
                            headers.set(HttpHeaders.CONTENT_TYPE, ct);
                            headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
                            if (conn.getHeaderField(HttpHeaders.CONTENT_RANGE) != null) {
                                headers.set(HttpHeaders.CONTENT_RANGE, conn.getHeaderField(HttpHeaders.CONTENT_RANGE));
                            }
                            long len = conn.getContentLengthLong();
                            if (len > 0) {
                                headers.set(HttpHeaders.CONTENT_LENGTH, String.valueOf(len));
                            }

                            HttpStatus status = (responseCode == 206) ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK;
                            InputStream is = conn.getInputStream();

                            StreamingResponseBody responseBody = outputStream -> {
                                try (InputStream in = is) {
                                    byte[] buffer = new byte[16384];
                                    int bytesRead;
                                    while ((bytesRead = in.read(buffer)) != -1) {
                                        outputStream.write(buffer, 0, bytesRead);
                                    }
                                    outputStream.flush();
                                } catch (java.io.IOException ignored) {}
                            };

                            return new ResponseEntity<>(responseBody, headers, status);
                        }
                        conn.disconnect();
                    } catch (java.net.ConnectException | java.net.SocketTimeoutException | java.net.UnknownHostException netEx) {
                        debugLog.append("direct_unreachable_").append(baseEndpoint).append("=").append(netEx.getClass().getSimpleName()).append("; ");
                        endpointUnreachable = true;
                        break;
                    } catch (Exception directEx) {
                        debugLog.append("direct_err_").append(targetBucket).append("=").append(directEx.getClass().getSimpleName()).append("; ");
                    }
                }
            }
        }

        // 3. Fallback to local filesystem storage
        try {
            Path filePath = Paths.get(localUploadDir, key);
            if (!Files.exists(filePath)) {
                filePath = Paths.get(key);
            }
            if (!Files.exists(filePath) && !s3Key.isBlank()) {
                filePath = Paths.get(localUploadDir, s3Key);
            }
            if (!Files.exists(filePath) && key.contains("recordings/")) {
                String sub = key.substring(key.indexOf("recordings/"));
                filePath = Paths.get(localUploadDir, sub);
            }
            if (!Files.exists(filePath) && !s3Key.isBlank()) {
                int lastSlash = s3Key.lastIndexOf('/');
                String fileNameOnly = lastSlash != -1 ? s3Key.substring(lastSlash + 1) : s3Key;
                Path recCandidate = Paths.get(localUploadDir, "recordings", fileNameOnly);
                if (Files.exists(recCandidate)) {
                    filePath = recCandidate;
                }
            }

            if (Files.exists(filePath) && !Files.isDirectory(filePath)) {
                File file = filePath.toFile();
                long fileLength = file.length();
                long start = 0;
                long end = fileLength - 1;

                HttpStatus status = HttpStatus.OK;
                HttpHeaders headers = new HttpHeaders();
                headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");

                String contentType = Files.probeContentType(filePath);
                if (contentType == null) {
                    if (key.endsWith(".webm")) contentType = "video/webm";
                    else if (key.endsWith(".mp4")) contentType = "video/mp4";
                    else if (key.endsWith(".jpg") || key.endsWith(".jpeg")) contentType = "image/jpeg";
                    else if (key.endsWith(".png")) contentType = "image/png";
                    else contentType = "application/octet-stream";
                }
                headers.set(HttpHeaders.CONTENT_TYPE, contentType);

                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    String[] ranges = rangeHeader.substring(6).split("-");
                    try {
                        start = Long.parseLong(ranges[0]);
                        if (ranges.length > 1 && !ranges[1].isBlank()) {
                            end = Long.parseLong(ranges[1]);
                        }
                    } catch (NumberFormatException ignored) {}

                    if (start > end || start >= fileLength) {
                        return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + fileLength)
                                .build();
                    }
                    end = Math.min(end, fileLength - 1);
                    status = HttpStatus.PARTIAL_CONTENT;
                    headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + fileLength);
                }

                long rangeLength = end - start + 1;
                headers.set(HttpHeaders.CONTENT_LENGTH, String.valueOf(rangeLength));

                final long finalStart = start;
                final long finalRangeLength = rangeLength;

                StreamingResponseBody responseBody = outputStream -> {
                    try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                        raf.seek(finalStart);
                        byte[] buffer = new byte[16384];
                        long remaining = finalRangeLength;
                        while (remaining > 0) {
                            int toRead = (int) Math.min(buffer.length, remaining);
                            int bytesRead = raf.read(buffer, 0, toRead);
                            if (bytesRead == -1) break;
                            outputStream.write(buffer, 0, bytesRead);
                            remaining -= bytesRead;
                        }
                        outputStream.flush();
                    } catch (java.io.IOException ignored) {
                        // Client closed video socket or scrubbed ahead
                    }
                };

                return new ResponseEntity<>(responseBody, headers, status);
            }
        } catch (Exception ex) {
            System.err.println("[MediaController] Local file read failed for key '" + key + "': " + ex.getMessage());
            debugLog.append("local_err=").append(ex.getMessage()).append("; ");
        }

        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .header("X-Media-Key", s3Key)
                .header("X-Media-Debug", debugLog.toString())
                .build();
    }

    private ResponseEntity<StreamingResponseBody> buildS3StreamResponse(
            ResponseInputStream<GetObjectResponse> s3Stream,
            String candidateKey,
            String rangeHeader) {
        GetObjectResponse response = s3Stream.response();

        long contentLength = response.contentLength() != null ? response.contentLength() : 0;
        String contentType = response.contentType();
        if (contentType == null || contentType.isBlank() || "binary/octet-stream".equals(contentType)) {
            contentType = inferContentType(candidateKey);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_TYPE, contentType);
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");

        HttpStatus status = HttpStatus.OK;
        if (rangeHeader != null && response.contentRange() != null) {
            status = HttpStatus.PARTIAL_CONTENT;
            headers.set(HttpHeaders.CONTENT_RANGE, response.contentRange());
        }
        if (contentLength > 0) {
            headers.set(HttpHeaders.CONTENT_LENGTH, String.valueOf(contentLength));
        }

        StreamingResponseBody responseBody = outputStream -> {
            try (InputStream is = s3Stream) {
                byte[] buffer = new byte[16384];
                int bytesRead;
                while ((bytesRead = is.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                }
                outputStream.flush();
            } catch (java.io.IOException ignored) {
                // Client closed video socket or scrubbed ahead
            }
        };

        return new ResponseEntity<>(responseBody, headers, status);
    }

    private String inferContentType(String key) {
        String lower = key != null ? key.toLowerCase(Locale.ROOT) : "";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    private String trimTrailingSlash(String value) {
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private String encodePathSegments(String path) {
        String[] parts = path.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(URLEncoder.encode(parts[i], StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }
}
