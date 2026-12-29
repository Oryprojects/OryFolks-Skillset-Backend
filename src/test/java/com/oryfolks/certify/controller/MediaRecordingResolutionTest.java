package com.oryfolks.certify.controller;

import com.oryfolks.certify.entity.ExamAttempt;
import com.oryfolks.certify.entity.RecordingSession;
import com.oryfolks.certify.repository.AccessAuditLogRepository;
import com.oryfolks.certify.repository.ExamAttemptRepository;
import com.oryfolks.certify.repository.RecordingSessionRepository;
import com.oryfolks.certify.service.impl.S3StorageService;
import com.oryfolks.certify.util.AdminUserHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class MediaRecordingResolutionTest {

    @Mock
    private S3StorageService s3StorageService;

    @Mock
    private RecordingSessionRepository recordingSessionRepository;

    @Mock
    private ExamAttemptRepository attemptRepository;

    @Mock
    private AccessAuditLogRepository auditLogRepository;

    @Mock
    private AdminUserHelper adminUserHelper;

    @Test
    void normalizeMediaUrlPreservesBucketsAndRewritesExpiredPresignedUrls() {
        AdminController controller = new AdminController();
        ReflectionTestUtils.setField(controller, "localUploadDir", "uploads");

        assertEquals(
                "/api/media/legacy-bucket/recordings/old-video.webm",
                controller.normalizeMediaUrl("http://49.205.66.47:9000/legacy-bucket/recordings/old-video.webm")
        );
        assertEquals(
                "/api/media/custom-old-bucket/recordings/old-video.webm",
                controller.normalizeMediaUrl("https://minio.oryfolks.com/custom-old-bucket/recordings/old-video.webm")
        );
        assertEquals(
                "/api/media/recordings/old-video.webm",
                controller.normalizeMediaUrl("https://old-bucket.s3.ap-south-1.amazonaws.com/recordings/old-video.webm?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Expires=604800")
        );
        assertEquals(
                "https://public-bucket.s3.ap-south-1.amazonaws.com/recordings/old-video.webm",
                controller.normalizeMediaUrl("https://public-bucket.s3.ap-south-1.amazonaws.com/recordings/old-video.webm")
        );
        assertEquals(
                "/api/media/uploads/recordings/old-video.webm",
                controller.normalizeMediaUrl("uploads/recordings/old-video.webm")
        );
    }

    @Test
    void getRecordingUrlSelectsNewestCompletedSessionAndProvidesHttpsFallback() {
        AdminController controller = new AdminController();
        ReflectionTestUtils.setField(controller, "recordingSessionRepository", recordingSessionRepository);
        ReflectionTestUtils.setField(controller, "attemptRepository", attemptRepository);
        ReflectionTestUtils.setField(controller, "auditLogRepository", auditLogRepository);
        ReflectionTestUtils.setField(controller, "adminUserHelper", adminUserHelper);
        ReflectionTestUtils.setField(controller, "localUploadDir", "uploads");

        UUID attemptId = UUID.randomUUID();
        ExamAttempt attempt = new ExamAttempt();
        attempt.setId(attemptId);

        RecordingSession failedOld = RecordingSession.builder()
                .id(UUID.randomUUID())
                .attempt(attempt)
                .status("FAILED")
                .videoUrl("")
                .startedAt(LocalDateTime.now().minusDays(14))
                .build();

        RecordingSession completedOld = RecordingSession.builder()
                .id(UUID.randomUUID())
                .attempt(attempt)
                .status("COMPLETED")
                .videoUrl("https://minio.oryfolks.com/old-proctoring-bucket/recordings/old-attempt.webm")
                .startedAt(LocalDateTime.now().minusDays(14))
                .endedAt(LocalDateTime.now().minusDays(14).plusMinutes(20))
                .build();

        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));
        when(recordingSessionRepository.findByAttemptId(attemptId)).thenReturn(List.of(failedOld, completedOld));
        when(adminUserHelper.resolveAdminName(any())).thenReturn("Admin");

        var response = controller.getRecordingUrl(attemptId, null);
        assertEquals(200, response.getStatusCode().value());
        Map<String, Object> data = response.getBody().getData();
        assertEquals("/api/media/old-proctoring-bucket/recordings/old-attempt.webm", data.get("url"));
        assertEquals("https://minio.oryfolks.com/old-proctoring-bucket/recordings/old-attempt.webm", data.get("fallbackUrl"));
    }

    @Test
    void mediaControllerResolvesOlderVideoFromDynamicallyDiscoveredBucket() throws Exception {
        MediaController mediaController = new MediaController();
        ReflectionTestUtils.setField(mediaController, "s3StorageService", s3StorageService);
        ReflectionTestUtils.setField(mediaController, "s3BucketName", "lms-advancements");
        ReflectionTestUtils.setField(mediaController, "s3Endpoint", "http://49.205.66.47:9000");
        ReflectionTestUtils.setField(mediaController, "localUploadDir", "uploads");

        byte[] videoBytes = "WEBM_OLD_DATA".getBytes(StandardCharsets.UTF_8);
        GetObjectResponse s3Meta = GetObjectResponse.builder()
                .contentLength((long) videoBytes.length)
                .contentType("video/webm")
                .build();
        ResponseInputStream<GetObjectResponse> s3Stream = new ResponseInputStream<>(
                s3Meta,
                AbortableInputStream.create(new ByteArrayInputStream(videoBytes))
        );

        when(s3StorageService.listBucketNames()).thenReturn(List.of("lms-advancements", "archive-2026-bucket"));
        when(s3StorageService.getObject(eq("lms-advancements"), anyString(), isNull()))
                .thenThrow(NoSuchKeyException.builder().message("not in current bucket").build());
        when(s3StorageService.getObject(eq("certify"), anyString(), isNull()))
                .thenThrow(NoSuchKeyException.builder().message("not in certify").build());
        when(s3StorageService.getObject(eq("lms-videos"), anyString(), isNull()))
                .thenThrow(NoSuchKeyException.builder().message("not in lms-videos").build());
        when(s3StorageService.getObject(eq("exam-recordings"), anyString(), isNull()))
                .thenThrow(NoSuchKeyException.builder().message("not in exam-recordings").build());
        when(s3StorageService.getObject(eq("archive-2026-bucket"), eq("recordings/older-attempt.webm"), isNull()))
                .thenReturn(s3Stream);

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(mediaController).build();
        MvcResult result = mockMvc.perform(get("/api/media/recordings/older-attempt.webm"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "video/webm"))
                .andExpect(content().bytes(videoBytes));
    }

    @Test
    void mediaControllerResolvesLocalFallbackFileWhenS3Unavailable(@TempDir Path tempDir) throws Exception {
        Path recordingsDir = tempDir.resolve("recordings");
        Files.createDirectories(recordingsDir);
        byte[] videoBytes = "LOCAL_OLD_WEBM".getBytes(StandardCharsets.UTF_8);
        Files.write(recordingsDir.resolve("legacy-local.webm"), videoBytes);

        MediaController mediaController = new MediaController();
        ReflectionTestUtils.setField(mediaController, "s3BucketName", "lms-advancements");
        ReflectionTestUtils.setField(mediaController, "s3Endpoint", "http://127.0.0.1:1");
        ReflectionTestUtils.setField(mediaController, "localUploadDir", tempDir.toString());

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(mediaController).build();
        MvcResult result = mockMvc.perform(get("/api/media/uploads/recordings/legacy-local.webm"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "video/webm"))
                .andExpect(content().bytes(videoBytes));
    }
}
