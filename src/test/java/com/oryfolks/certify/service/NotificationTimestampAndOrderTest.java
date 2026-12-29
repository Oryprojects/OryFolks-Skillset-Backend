package com.oryfolks.certify.service;

import com.oryfolks.certify.config.JacksonConfig;
import com.oryfolks.certify.controller.AdminController;
import com.oryfolks.certify.entity.*;
import com.oryfolks.certify.enums.ResultPublishStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.repository.*;
import com.oryfolks.certify.response.ApiResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class NotificationTimestampAndOrderTest {

    @Mock private UserRepository userRepository;
    @Mock private ExamAttemptRepository attemptRepository;
    @Mock private AttemptAnswerRepository attemptAnswerRepository;
    @Mock private IntegrityViolationRepository integrityViolationRepository;
    @Mock private CompetencyBandRepository competencyBandRepository;
    @Mock private ApprovalRequestRepository approvalRepository;
    @Mock private ExamRepository examRepository;

    @InjectMocks
    private CandidateService candidateService;

    private AdminController adminController;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(candidateService, "overrideLockDurationDays", 1);

        adminController = new AdminController();
        ReflectionTestUtils.setField(adminController, "approvalRepository", approvalRepository);
    }

    @Test
    void adminNotificationsFormatUtcTimestampsWithZAndSortNewestFirst() {
        ApprovalRequest older = ApprovalRequest.builder()
                .id("req-old")
                .type("FOUR_EYES_REVIEW")
                .label("Older Escalation")
                .requestedBy("Admin")
                .status("PENDING")
                .requestedAt(LocalDateTime.of(2026, 12, 9, 4, 30, 0)) // 10:00 IST
                .build();

        ApprovalRequest newer = ApprovalRequest.builder()
                .id("req-new")
                .type("CANDIDATE_UNLOCK")
                .label("Newer Unlock")
                .requestedBy("Candidate")
                .status("PENDING")
                .requestedAt(LocalDateTime.of(2026, 12, 9, 5, 50, 0)) // 11:20 IST
                .build();

        // Simulate repository returning out-of-order list
        when(approvalRepository.findByStatusOrderByRequestedAtDesc("PENDING"))
                .thenReturn(List.of(older, newer));

        ResponseEntity<ApiResponse<List<Map<String, Object>>>> res = adminController.getNotifications();
        List<Map<String, Object>> list = res.getBody().getData();
        assertEquals(2, list.size());

        assertEquals("req-new", list.get(0).get("id"));
        assertEquals("2026-12-09T05:50:00Z", list.get(0).get("time"));
        assertEquals("2026-12-09T05:50:00Z", list.get(0).get("ts"));

        assertEquals("req-old", list.get(1).get("id"));
        assertEquals("2026-12-09T04:30:00Z", list.get(1).get("time"));
        assertEquals("2026-12-09T04:30:00Z", list.get(1).get("ts"));
    }

    @Test
    void candidateNotificationsSortDescendingAcrossAllTypesAndUseUtcZ() {
        UUID candidateId = UUID.randomUUID();
        User candidate = User.builder()
                .id(candidateId)
                .username("m.lokesh")
                .role(UserRole.ROLE_CANDIDATE)
                .build();

        Exam exam = Exam.builder()
                .id(UUID.randomUUID())
                .title("Core Java")
                .durationMinutes(30)
                .build();

        // Use dynamic UTC timestamps so the 1-day override window remains active regardless of execution date
        LocalDateTime baseUtc = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime unlockTime = baseUtc.minusMinutes(90);
        LocalDateTime attemptEndTime = baseUtc.minusMinutes(75);
        LocalDateTime submittedTime = baseUtc.minusMinutes(50);
        LocalDateTime publishedTime = baseUtc.minusMinutes(10);

        // Unlock approved (earliest event)
        ApprovalRequest olderUnlock = ApprovalRequest.builder()
                .id("unlock-1000")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + exam.getId())
                .status("APPROVED")
                .resolvedAt(unlockTime)
                .build();

        // Attempt ended earlier, but published latest
        ExamAttempt publishedLater = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.PASSED)
                .resultPublishStatus(ResultPublishStatus.PUBLISHED)
                .endTime(attemptEndTime)
                .publishedAt(publishedTime)
                .build();

        // Attempt submitted in the middle (not published yet)
        ExamAttempt submittedMiddle = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.SUBMITTED)
                .resultPublishStatus(ResultPublishStatus.PENDING)
                .submittedAt(submittedTime)
                .endTime(submittedTime)
                .build();

        when(userRepository.findByUsername("m.lokesh")).thenReturn(Optional.of(candidate));
        when(examRepository.findById(exam.getId())).thenReturn(Optional.of(exam));
        when(approvalRepository.findByTypeAndTargetIdStartingWithAndStatus(
                "CANDIDATE_UNLOCK", candidateId.toString(), "APPROVED"))
                .thenReturn(List.of(olderUnlock));
        // Returned intentionally with submittedMiddle before publishedLater
        when(attemptRepository.findByCandidateIdOrderByEndTimeDesc(candidateId))
                .thenReturn(List.of(submittedMiddle, publishedLater));

        List<Map<String, Object>> notifs = candidateService.getNotifications("m.lokesh");
        assertEquals(3, notifs.size());

        // Must be strictly newest first: publishedTime -> submittedTime -> unlockTime
        assertEquals("Exam Result Published", notifs.get(0).get("title"));
        assertEquals(JacksonConfig.formatUtc(publishedTime), notifs.get(0).get("time"));

        assertEquals("Exam Completed", notifs.get(1).get("title"));
        assertEquals(JacksonConfig.formatUtc(submittedTime), notifs.get(1).get("time"));

        assertEquals("Retry Approved", notifs.get(2).get("title"));
        assertEquals(JacksonConfig.formatUtc(unlockTime), notifs.get(2).get("time"));
    }
}
