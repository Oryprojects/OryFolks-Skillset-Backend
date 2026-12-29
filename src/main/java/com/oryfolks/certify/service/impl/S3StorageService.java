package com.oryfolks.certify.service.impl;

import com.oryfolks.certify.service.StorageService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutBucketPolicyRequest;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;

@Service("s3")
@ConditionalOnExpression("'${app.storage.provider:s3}'.equalsIgnoreCase('s3') || '${app.storage.provider:s3}'.equalsIgnoreCase('minio') || '${app.storage.provider:s3}'.equalsIgnoreCase('aws')")
public class S3StorageService implements StorageService {

    @Value("${app.storage.s3.bucket-name}")
    private String bucketName;

    @Value("${app.storage.s3.region:us-east-1}")
    private String region;

    @Value("${app.storage.s3.access-key}")
    private String accessKey;

    @Value("${app.storage.s3.secret-key}")
    private String secretKey;

    @Value("${app.storage.s3.endpoint:}")
    private String endpoint;

    @Value("${app.storage.s3.internal-endpoint:}")
    private String internalEndpoint;

    private volatile S3Client s3Client;
    private volatile String activeEndpoint;
    private volatile S3Client configuredS3Client;

    @PostConstruct
    public void init() {
        if (bucketName == null || bucketName.isBlank()) {
            bucketName = "certify";
        }
        if (region == null || region.isBlank()) {
            region = "us-east-1";
        }
        if (accessKey == null || accessKey.isBlank() ||
            secretKey == null || secretKey.isBlank()) {
            throw new IllegalStateException("AWS S3 / MinIO configurations (access-key, secret-key) are missing but S3/MinIO storage provider is selected.");
        }

        refreshWorkingClient();

        System.out.println("=================================================================");
        System.out.println("=== INITIALIZING S3/MINIO STORAGE SERVICE =======================");
        System.out.println("Target Bucket:   " + bucketName);
        System.out.println("Public Endpoint: " + (endpoint != null && !endpoint.isBlank() ? endpoint : "AWS S3 default"));
        System.out.println("Active Endpoint: " + (activeEndpoint != null ? activeEndpoint : "AWS S3 default"));
        System.out.println("Region:          " + region);
        System.out.println("Access Key:      " + accessKey);
        System.out.println("=================================================================");

        ensureBucketAndPolicy(s3Client);
    }

    public synchronized S3Client getWorkingClient() {
        if (s3Client == null) {
            refreshWorkingClient();
        }
        return s3Client;
    }

    public synchronized S3Client refreshWorkingClient() {
        if (endpoint == null || endpoint.trim().isEmpty()) {
            this.activeEndpoint = null;
            this.s3Client = buildClientForEndpoint(null);
            return this.s3Client;
        }
        String resolved = resolveWorkingEndpoint(internalEndpoint, endpoint);
        this.activeEndpoint = resolved;
        this.s3Client = buildClientForEndpoint(resolved);
        System.out.println("[S3StorageService] Initialized S3Client pointing to working endpoint: " + resolved);
        return this.s3Client;
    }

    public String getActiveEndpoint() {
        if (activeEndpoint == null && endpoint != null && !endpoint.isBlank()) {
            getWorkingClient();
        }
        return activeEndpoint;
    }

    private S3Client buildClientForEndpoint(String endpointUrl) {
        var builder = S3Client.builder()
                .region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKey, secretKey)
                ))
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallTimeout(Duration.ofMinutes(5))
                        .apiCallAttemptTimeout(Duration.ofMinutes(5))
                        .build());

        if (endpointUrl != null && !endpointUrl.isBlank()) {
            builder.endpointOverride(URI.create(endpointUrl.trim()))
                   .forcePathStyle(true);
        }
        return builder.build();
    }

    private void ensureBucketAndPolicy(S3Client client) {
        if (client == null) return;
        try {
            client.headBucket(HeadBucketRequest.builder().bucket(bucketName).build());
            System.out.println("Storage bucket verified and accessible: " + bucketName);
        } catch (NoSuchBucketException e) {
            createBucketSafe(client);
        } catch (S3Exception e) {
            String errCode = e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : "";
            if (e.statusCode() == 404 || "NoSuchBucket".equalsIgnoreCase(errCode)) {
                createBucketSafe(client);
            } else {
                System.err.println("Warning: MinIO/S3 Storage endpoint '" + activeEndpoint + "' returned S3 exception (" + e.statusCode() + "): " + e.getMessage());
            }
        } catch (Exception e) {
            System.err.println("Warning: MinIO/S3 Storage endpoint '" + activeEndpoint + "' is currently unreachable: " + e.getMessage() + ". Backend server will continue startup in resilient mode.");
        }

        // Set public read bucket policy to allow anonymous access to uploaded recordings/snapshots
        try {
            String policyJson = "{\n" +
                    "  \"Version\": \"2012-10-17\",\n" +
                    "  \"Statement\": [\n" +
                    "    {\n" +
                    "      \"Sid\": \"PublicRead\",\n" +
                    "      \"Effect\": \"Allow\",\n" +
                    "      \"Principal\": \"*\",\n" +
                    "      \"Action\": [\"s3:GetObject\"],\n" +
                    "      \"Resource\": [\"arn:aws:s3:::" + bucketName + "/*\"]\n" +
                    "    }\n" +
                    "  ]\n" +
                    "}";
            client.putBucketPolicy(PutBucketPolicyRequest.builder()
                    .bucket(bucketName)
                    .policy(policyJson)
                    .build());
            System.out.println("Successfully set bucket public read policy for: " + bucketName);
        } catch (Exception ex) {
            System.err.println("WARNING: Failed to set bucket public read policy: " + ex.getMessage());
        }
    }

    private void createBucketSafe(S3Client client) {
        try {
            client.createBucket(CreateBucketRequest.builder().bucket(bucketName).build());
            System.out.println("Successfully created storage bucket: " + bucketName);
        } catch (Exception ex) {
            System.err.println("Warning: Failed to auto-create storage bucket '" + bucketName + "': " + ex.getMessage());
        }
    }

    @Override
    public String uploadFile(MultipartFile file, String folderName) {
        S3Client client = getWorkingClient();
        if (client == null) {
            throw new RuntimeException("S3 Storage Service is not configured. Configure AWS credentials in properties.");
        }

        try {
            String originalFileName = file.getOriginalFilename();
            String extension = "";
            if (originalFileName != null && originalFileName.contains(".")) {
                extension = originalFileName.substring(originalFileName.lastIndexOf("."));
            }
            String key = folderName + "/" + UUID.randomUUID().toString() + extension;

            String contentType = file.getContentType();
            if (key.endsWith(".webm")) {
                contentType = "video/webm";
            } else if (key.endsWith(".jpg") || key.endsWith(".jpeg")) {
                contentType = "image/jpeg";
            } else if (key.endsWith(".png")) {
                contentType = "image/png";
            }

            PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .contentType(contentType)
                    .build();

            byte[] bytes = file.getBytes();
            try {
                client.putObject(putObjectRequest, RequestBody.fromBytes(bytes));
            } catch (Exception firstAttemptEx) {
                System.err.println("[S3StorageService] First MinIO upload attempt failed for key '" + key + "': "
                        + firstAttemptEx.getMessage() + ". Refreshing MinIO endpoint and retrying...");
                client = refreshWorkingClient();
                ensureBucketAndPolicy(client);
                client.putObject(putObjectRequest, RequestBody.fromBytes(bytes));
            }

            // Return canonical public S3 resource URL
            if (endpoint != null && !endpoint.isBlank()) {
                String baseEndpoint = endpoint.trim();
                if (!baseEndpoint.endsWith("/")) {
                    baseEndpoint += "/";
                }
                return baseEndpoint + bucketName + "/" + key;
            } else {
                return String.format("https://%s.s3.%s.amazonaws.com/%s", bucketName, region, key);
            }

        } catch (IOException e) {
            throw new RuntimeException("Failed to upload file to S3", e);
        }
    }

    public ResponseInputStream<GetObjectResponse> getObject(String key, String range) {
        return getObject(bucketName, key, range);
    }

    public ResponseInputStream<GetObjectResponse> getObject(String targetBucket, String key, String range) {
        S3Client client = getWorkingClient();
        if (client == null) {
            throw new RuntimeException("S3 Storage Service is not configured.");
        }
        String bucketToUse = (targetBucket != null && !targetBucket.isBlank()) ? targetBucket : bucketName;
        GetObjectRequest.Builder builder = GetObjectRequest.builder()
                .bucket(bucketToUse)
                .key(key);
        if (range != null && !range.isBlank()) {
            builder.range(range);
        }
        try {
            return client.getObject(builder.build());
        } catch (NoSuchBucketException | software.amazon.awssdk.services.s3.model.NoSuchKeyException notFound) {
            throw notFound;
        } catch (S3Exception s3Ex) {
            int code = s3Ex.statusCode();
            if (code == 400 || code == 403 || code == 404) {
                throw s3Ex;
            }
            client = refreshWorkingClient();
            return client.getObject(builder.build());
        } catch (Exception ex) {
            client = refreshWorkingClient();
            return client.getObject(builder.build());
        }
    }

    public ResponseInputStream<GetObjectResponse> getObjectFromConfiguredEndpoint(String targetBucket, String key, String range) {
        if (endpoint == null || endpoint.isBlank()) {
            return null;
        }
        String trimmedConfigured = endpoint.trim();
        if (trimmedConfigured.equals(activeEndpoint)) {
            return null;
        }
        S3Client cfgClient = getOrCreateConfiguredClient(trimmedConfigured);
        String bucketToUse = (targetBucket != null && !targetBucket.isBlank()) ? targetBucket : bucketName;
        GetObjectRequest.Builder builder = GetObjectRequest.builder()
                .bucket(bucketToUse)
                .key(key);
        if (range != null && !range.isBlank()) {
            builder.range(range);
        }
        return cfgClient.getObject(builder.build());
    }

    private synchronized S3Client getOrCreateConfiguredClient(String trimmedConfigured) {
        if (configuredS3Client == null) {
            configuredS3Client = buildClientForEndpoint(trimmedConfigured);
        }
        return configuredS3Client;
    }

    public List<String> listBucketNames() {
        Set<String> names = new LinkedHashSet<>();
        try {
            S3Client client = getWorkingClient();
            if (client != null) {
                client.listBuckets().buckets().forEach(b -> {
                    if (b.name() != null && !b.name().isBlank()) {
                        names.add(b.name());
                    }
                });
            }
        } catch (Exception ignored) {
        }
        try {
            if (endpoint != null && !endpoint.isBlank() && !endpoint.trim().equals(activeEndpoint)) {
                S3Client cfgClient = getOrCreateConfiguredClient(endpoint.trim());
                cfgClient.listBuckets().buckets().forEach(b -> {
                    if (b.name() != null && !b.name().isBlank()) {
                        names.add(b.name());
                    }
                });
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(names);
    }

    public String getBucketName() {
        return bucketName;
    }

    private String resolveWorkingEndpoint(String internal, String configured) {
        int defaultPort = 9000;
        if (configured != null && !configured.isBlank()) {
            try {
                URI uri = URI.create(configured.trim());
                if (uri.getPort() > 0) defaultPort = uri.getPort();
            } catch (Exception ignored) {}
        }
        final int port = defaultPort;

        List<String> priorityCandidates = new ArrayList<>();
        if (internal != null && !internal.isBlank()) {
            priorityCandidates.add(internal.trim());
        }
        priorityCandidates.add("http://minio:" + port);
        priorityCandidates.add("http://lms-minio:" + port);
        priorityCandidates.add("http://lms_minio:" + port);
        priorityCandidates.add("http://ory-minio:" + port);
        priorityCandidates.add("http://oryfolks-minio:" + port);
        priorityCandidates.add("http://minio-server:" + port);
        priorityCandidates.add("http://minio-service:" + port);
        priorityCandidates.add("http://s3:" + port);
        priorityCandidates.add("http://host.docker.internal:" + port);
        priorityCandidates.add("http://127.0.0.1:" + port);
        priorityCandidates.add("http://localhost:" + port);

        String dockerGw = getDockerHostGateway();
        if (dockerGw != null && !dockerGw.isBlank()) {
            priorityCandidates.add("http://" + dockerGw + ":" + port);
        }

        if (System.getenv("KUBERNETES_SERVICE_HOST") != null) {
            for (Map.Entry<String, String> env : System.getenv().entrySet()) {
                String k = env.getKey();
                String v = env.getValue();
                if (v != null && !v.isBlank() && k.endsWith("_SERVICE_HOST")) {
                    String upper = k.toUpperCase();
                    if (upper.contains("MINIO") || upper.contains("S3") || upper.contains("STORAGE") || upper.contains("OBJECT")) {
                        String prefix = k.substring(0, k.length() - "_SERVICE_HOST".length());
                        String svcPortStr = System.getenv(prefix + "_SERVICE_PORT");
                        int svcPort = port;
                        if (svcPortStr != null && svcPortStr.matches("\\d+")) {
                            int parsed = Integer.parseInt(svcPortStr);
                            if (parsed != 9001) svcPort = parsed;
                        }
                        priorityCandidates.add("http://" + v.trim() + ":" + svcPort);
                        priorityCandidates.add("http://" + v.trim() + ":" + port);
                    }
                }
            }
            String[] k8sServices = {"minio", "minio-service", "lms-minio", "ory-minio", "oryfolks-minio", "minio-hl", "s3"};
            String[] k8sNamespaces = {"default", "minio", "minio-system", "minio-operator", "storage", "lms", "oryfolks", "oryskillset", "proctoring", "infra", "apps", "prod"};
            for (String svc : k8sServices) {
                for (String ns : k8sNamespaces) {
                    String host = svc + "." + ns + ".svc.cluster.local";
                    if (isDnsResolvable(host)) {
                        priorityCandidates.add("http://" + host + ":" + port);
                    }
                }
            }
        }

        Set<String> uniquePriority = new LinkedHashSet<>(priorityCandidates);
        System.out.println("[S3StorageService] Probing priority MinIO candidates: " + uniquePriority);
        for (String candidate : uniquePriority) {
            if (isWorkingMinioEndpoint(candidate, 1500)) {
                System.out.println("[S3StorageService] SUCCESS: Verified working MinIO endpoint: " + candidate);
                return candidate;
            }
        }

        Set<String> scanCandidates = new LinkedHashSet<>();
        for (String arpIp : getArpNeighbors()) {
            scanCandidates.add("http://" + arpIp + ":" + port);
        }
        for (String subnet : getContainerSubnetPrefixes()) {
            for (int i = 1; i <= 30; i++) {
                scanCandidates.add("http://" + subnet + i + ":" + port);
            }
        }
        for (int b = 17; b <= 21; b++) {
            for (int i = 1; i <= 20; i++) {
                scanCandidates.add("http://172." + b + ".0." + i + ":" + port);
            }
        }
        scanCandidates.removeAll(uniquePriority);

        List<String> openInternal = findOpenTcpEndpoints(scanCandidates, 350);
        if (!openInternal.isEmpty()) {
            for (String candidate : openInternal) {
                if (isWorkingMinioEndpoint(candidate, 1500)) {
                    System.out.println("[S3StorageService] SUCCESS: Verified working MinIO endpoint: " + candidate);
                    return candidate;
                }
            }
        }

        if (configured != null && !configured.isBlank()) {
            String trimmedConfigured = configured.trim();
            if (isWorkingMinioEndpoint(trimmedConfigured, 2000)) {
                System.out.println("[S3StorageService] SUCCESS: Verified working configured MinIO endpoint: " + trimmedConfigured);
                return trimmedConfigured;
            }
        }

        String fallback = (configured != null && !configured.isBlank()) ? configured.trim() : "http://49.205.66.47:" + port;
        System.err.println("[S3StorageService] No internal MinIO endpoint responded. Using fallback: " + fallback);
        return fallback;
    }

    private boolean isDnsResolvable(String host) {
        try {
            InetAddress.getByName(host);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private List<String> findOpenTcpEndpoints(Collection<String> endpoints, int timeoutMs) {
        if (endpoints == null || endpoints.isEmpty()) return Collections.emptyList();
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(endpoints.size(), 32));
        List<String> open = new CopyOnWriteArrayList<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (String ep : endpoints) {
            futures.add(CompletableFuture.runAsync(() -> {
                if (isTcpPortOpen(ep, timeoutMs)) {
                    open.add(ep);
                }
            }, executor));
        }
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(2500, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        } finally {
            executor.shutdownNow();
        }
        return open;
    }

    private boolean isTcpPortOpen(String endpointUrl, int timeoutMs) {
        try {
            URI uri = URI.create(endpointUrl.trim());
            String host = uri.getHost();
            if (host == null || host.isBlank()) return false;
            int port = uri.getPort();
            if (port <= 0) {
                port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), timeoutMs);
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isWorkingMinioEndpoint(String endpointUrl, int timeoutMs) {
        if (endpointUrl == null || endpointUrl.isBlank()) return false;
        if (!isTcpPortOpen(endpointUrl, Math.max(timeoutMs, 500))) return false;
        if (!isMinioHttp(endpointUrl, Math.max(timeoutMs, 1500))) return false;

        try (S3Client testClient = buildClientForEndpoint(endpointUrl.trim())) {
            testClient.headBucket(HeadBucketRequest.builder().bucket(bucketName).build());
            return true;
        } catch (NoSuchBucketException e) {
            return true;
        } catch (S3Exception s3Ex) {
            String reqId = s3Ex.requestId();
            if (s3Ex.statusCode() == 404 || (reqId != null && !reqId.isBlank() && s3Ex.statusCode() != 403)) {
                return true;
            }
            return false;
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean isMinioHttp(String endpointUrl, int timeoutMs) {
        HttpURLConnection conn = null;
        HttpURLConnection rootConn = null;
        try {
            String base = endpointUrl.trim();
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);

            URL url = URI.create(base + "/minio/health/live").toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(false);

            int code = conn.getResponseCode();
            String serverHeader = conn.getHeaderField("Server");
            String contentType = conn.getContentType();
            boolean isHtml = contentType != null && contentType.toLowerCase().contains("text/html");
            if ((code == 200 && !isHtml) || (serverHeader != null && serverHeader.toLowerCase().contains("minio"))) {
                return true;
            }

            URL rootUrl = URI.create(base + "/").toURL();
            rootConn = (HttpURLConnection) rootUrl.openConnection();
            rootConn.setRequestMethod("GET");
            rootConn.setConnectTimeout(timeoutMs);
            rootConn.setReadTimeout(timeoutMs);
            rootConn.setInstanceFollowRedirects(false);
            rootConn.getResponseCode();

            String rootServer = rootConn.getHeaderField("Server");
            String s3Header = rootConn.getHeaderField("x-amz-request-id");
            String minioDeployment = rootConn.getHeaderField("x-minio-deployment-id");

            return (rootServer != null && rootServer.toLowerCase().contains("minio"))
                    || (s3Header != null && !s3Header.isBlank())
                    || (minioDeployment != null && !minioDeployment.isBlank());
        } catch (Exception ignored) {
            return false;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
            if (rootConn != null) try { rootConn.disconnect(); } catch (Exception ignored) {}
        }
    }

    private String getDockerHostGateway() {
        try {
            File routeFile = new File("/proc/net/route");
            if (routeFile.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(routeFile))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String[] tokens = line.trim().split("\\s+");
                        if (tokens.length >= 3 && "00000000".equals(tokens[1])) {
                            long gw = Long.parseLong(tokens[2], 16);
                            return String.format("%d.%d.%d.%d", (gw & 0xff), ((gw >> 8) & 0xff), ((gw >> 16) & 0xff), ((gw >> 24) & 0xff));
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private List<String> getContainerSubnetPrefixes() {
        List<String> subnets = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (iface.isLoopback() || !iface.isUp()) continue;
                for (InterfaceAddress addr : iface.getInterfaceAddresses()) {
                    InetAddress inet = addr.getAddress();
                    if (inet instanceof Inet4Address && !inet.isLoopbackAddress()) {
                        String ip = inet.getHostAddress();
                        int lastDot = ip.lastIndexOf('.');
                        if (lastDot > 0) {
                            String prefix = ip.substring(0, lastDot + 1);
                            if (!subnets.contains(prefix)) {
                                subnets.add(prefix);
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return subnets;
    }

    private List<String> getArpNeighbors() {
        List<String> list = new ArrayList<>();
        try {
            File arp = new File("/proc/net/arp");
            if (arp.exists()) {
                try (BufferedReader reader = new BufferedReader(new FileReader(arp))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String[] tokens = line.trim().split("\\s+");
                        if (tokens.length >= 1 && tokens[0].matches("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) {
                            list.add(tokens[0]);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return list;
    }
}
