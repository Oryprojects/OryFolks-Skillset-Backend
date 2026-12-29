package com.oryfolks.certify.service;

import com.oryfolks.certify.controller.AdminController;
import com.oryfolks.certify.dto.AttemptHistoryResponseDTO;
import com.oryfolks.certify.dto.StartExamRequestDTO;
import com.oryfolks.certify.dto.StartExamResponseDTO;
import com.oryfolks.certify.entity.ApprovalRequest;
import com.oryfolks.certify.entity.Exam;
import com.oryfolks.certify.entity.ExamAttempt;
import com.oryfolks.certify.entity.Question;
import com.oryfolks.certify.entity.User;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.exception.BadRequestException;
import com.oryfolks.certify.repository.*;
import com.oryfolks.certify.response.ApiResponse;
import com.oryfolks.certify.util.RetryLockEvaluator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class RetryLockOverrideExpirationTest {

    @Mock private ExamAttemptRepository attemptRepository;
    @Mock private UserRepository userRepository;
    @Mock private ExamRepository examRepository;
    @Mock private QuestionRepository questionRepository;
    @Mock private AttemptAnswerRepository attemptAnswerRepository;
    @Mock private IntegrityViolationRepository integrityViolationRepository;
    @Mock private AnswerRepository answerRepository;
    @Mock private ExamAttemptQuestionRepository examAttemptQuestionRepository;
    @Mock private StorageService storageService;
    @Mock private CompetencyBandRepository competencyBandRepository;
    @Mock private ApprovalRequestRepository approvalRepository;
    @Mock private ExamViolationRepository examViolationRepository;

    private AttemptService attemptService;
    private CandidateService candidateService;
    private AdminController adminController;

    private UUID candidateId;
    private UUID examId;
    private User candidate;
    private Exam exam;

    @BeforeEach
    void setUp() {
        attemptService = new AttemptService(
                attemptRepository,
                userRepository,
                examRepository,
                questionRepository,
                attemptAnswerRepository,
                integrityViolationRepository,
                answerRepository,
                examAttemptQuestionRepository,
                storageService,
                competencyBandRepository,
                approvalRepository,
                examViolationRepository
        );
        ReflectionTestUtils.setField(attemptService, "retryLockDurationDays", 3);
        ReflectionTestUtils.setField(attemptService, "overrideLockDurationDays", 2);

        candidateService = new CandidateService(
                userRepository,
                attemptRepository,
                attemptAnswerRepository,
                integrityViolationRepository,
                competencyBandRepository,
                approvalRepository,
                examRepository
        );
        ReflectionTestUtils.setField(candidateService, "retryLockDurationDays", 3);
        ReflectionTestUtils.setField(candidateService, "overrideLockDurationDays", 2);

        adminController = new AdminController();
        ReflectionTestUtils.setField(adminController, "userRepository", userRepository);
        ReflectionTestUtils.setField(adminController, "examRepository", examRepository);
        ReflectionTestUtils.setField(adminController, "attemptRepository", attemptRepository);
        ReflectionTestUtils.setField(adminController, "approvalRepository", approvalRepository);
        ReflectionTestUtils.setField(adminController, "retryLockDurationDays", 3);
        ReflectionTestUtils.setField(adminController, "overrideLockDurationDays", 2);

        candidateId = UUID.randomUUID();
        examId = UUID.randomUUID();

        candidate = User.builder()
                .id(candidateId)
                .username("cand.test")
                .fullName("Candidate Test")
                .role(UserRole.ROLE_CANDIDATE)
                .build();

        exam = Exam.builder()
                .id(examId)
                .title("Java Certification")
                .stack("Java")
                .status(ExamStatus.ACTIVE)
                .durationMinutes(30)
                .perAttempt(1)
                .totalMarks(100)
                .passMark(60)
                .build();
    }

    @Test
    void evaluator_reapplies3DayLockAfter2DayOverrideExpires_whenNotAttempted() {
        LocalDateTime day0 = LocalDateTime.of(2026, 12, 10, 10, 0);
        ExamAttempt attempt = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.FAILED)
                .retryOverrideApproved(true)
                .createdAt(day0.minusMinutes(30))
                .endTime(day0)
                .build();

        ApprovalRequest approval = ApprovalRequest.builder()
                .id("ovr-1")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .resolvedAt(day0.plusHours(1))
                .build();

        // Day 1: inside 2-day override window -> unlocked
        RetryLockEvaluator.LockEvaluation duringOverride = RetryLockEvaluator.evaluate(
                attempt, List.of(attempt), approval, 3, 2, day0.plusDays(1));
        assertTrue(duringOverride.overrideActive());
        assertFalse(duringOverride.locked());
        assertTrue(duringOverride.canAttempt());
        assertEquals(0, duringOverride.retryDaysLeft());

        // Day 2 + 2h (1h after 2-day override expires): standard 3-day lock starts fresh -> Locked 3d left
        RetryLockEvaluator.LockEvaluation afterOverrideExpired = RetryLockEvaluator.evaluate(
                attempt, List.of(attempt), approval, 3, 2, day0.plusDays(2).plusHours(2));
        assertFalse(afterOverrideExpired.overrideActive());
        assertTrue(afterOverrideExpired.withinStandardLock());
        assertTrue(afterOverrideExpired.locked());
        assertFalse(afterOverrideExpired.canAttempt());
        assertEquals(3, afterOverrideExpired.retryDaysLeft());

        // Day 3 + 2h: 2 days left in the reapplied 3-day lock window
        RetryLockEvaluator.LockEvaluation midReappliedLock = RetryLockEvaluator.evaluate(
                attempt, List.of(attempt), approval, 3, 2, day0.plusDays(3).plusHours(2));
        assertTrue(midReappliedLock.locked());
        assertFalse(midReappliedLock.canAttempt());
        assertEquals(2, midReappliedLock.retryDaysLeft());

        // Day 5 + 2h (after expiresAt + 3 days): reapplied 3-day standard lock expired -> unlocked
        RetryLockEvaluator.LockEvaluation afterStandardLock = RetryLockEvaluator.evaluate(
                attempt, List.of(attempt), approval, 3, 2, day0.plusDays(5).plusHours(2));
        assertFalse(afterStandardLock.overrideActive());
        assertFalse(afterStandardLock.withinStandardLock());
        assertFalse(afterStandardLock.locked());
        assertTrue(afterStandardLock.canAttempt());
        assertEquals(0, afterStandardLock.retryDaysLeft());
    }

    @Test
    void evaluator_shows3DaysLeftImmediatelyAfterOverrideExpiresEvenAcrossMidnight() {
        LocalDateTime attemptEnd = LocalDateTime.of(2026, 12, 10, 23, 50);
        LocalDateTime approvedAt = LocalDateTime.of(2026, 12, 10, 23, 55); // 2-day override expires Dec 12 23:55
        ExamAttempt attempt = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.FAILED)
                .retryOverrideApproved(true)
                .createdAt(attemptEnd.minusMinutes(20))
                .endTime(attemptEnd)
                .build();

        ApprovalRequest approval = ApprovalRequest.builder()
                .id("ovr-midnight")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .resolvedAt(approvedAt)
                .build();

        // 10 minutes after override expires (Dec 13 00:05): standard 3-day lock just started -> 3d left
        RetryLockEvaluator.LockEvaluation justAfterExpiry = RetryLockEvaluator.evaluate(
                attempt, List.of(attempt), approval, 3, 2, LocalDateTime.of(2026, 12, 13, 0, 5));
        assertFalse(justAfterExpiry.overrideActive());
        assertTrue(justAfterExpiry.locked());
        assertFalse(justAfterExpiry.canAttempt());
        assertEquals(3, justAfterExpiry.retryDaysLeft());
    }

    @Test
    void evaluator_reapplies30DayLockAfter7DayOverrideExpires() {
        LocalDateTime day0 = LocalDateTime.of(2026, 11, 1, 10, 0);
        ExamAttempt attempt = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.TERMINATED)
                .retryOverrideApproved(true)
                .createdAt(day0.minusMinutes(15))
                .endTime(day0)
                .build();

        ApprovalRequest approval = ApprovalRequest.builder()
                .id("ovr-30-7")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .resolvedAt(day0.plusHours(1))
                .build();

        // Day 5: inside 7-day override -> unlocked
        RetryLockEvaluator.LockEvaluation day5 = RetryLockEvaluator.evaluate(
                attempt, List.of(attempt), approval, 30, 7, day0.plusDays(5));
        assertTrue(day5.overrideActive());
        assertFalse(day5.locked());
        assertTrue(day5.canAttempt());

        // Day 8 (~23h after 7-day override expired): 30-day standard lock starts fresh -> Locked 30d left
        RetryLockEvaluator.LockEvaluation day8 = RetryLockEvaluator.evaluate(
                attempt, List.of(attempt), approval, 30, 7, day0.plusDays(8));
        assertFalse(day8.overrideActive());
        assertTrue(day8.locked());
        assertFalse(day8.canAttempt());
        assertEquals(30, day8.retryDaysLeft());

        // Day 38 (after expiresAt + 30 days): 30-day lock expired -> unlocked
        RetryLockEvaluator.LockEvaluation day38 = RetryLockEvaluator.evaluate(
                attempt, List.of(attempt), approval, 30, 7, day0.plusDays(38));
        assertFalse(day38.locked());
        assertTrue(day38.canAttempt());
        assertEquals(0, day38.retryDaysLeft());
    }

    @Test
    void evaluator_locksNewAttemptFor3DaysWhenCandidateAttemptsDuringOverride() {
        LocalDateTime day0 = LocalDateTime.of(2026, 12, 10, 10, 0);
        ExamAttempt attempt1 = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.FAILED)
                .retryOverrideApproved(true)
                .createdAt(day0.minusMinutes(30))
                .endTime(day0)
                .build();

        ApprovalRequest approval = ApprovalRequest.builder()
                .id("ovr-consumed")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .resolvedAt(day0.plusHours(1))
                .build();

        LocalDateTime day1 = day0.plusDays(1);
        ExamAttempt attempt2 = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.FAILED)
                .retryOverrideApproved(false)
                .createdAt(day1.minusMinutes(20))
                .endTime(day1)
                .build();

        List<ExamAttempt> history = List.of(attempt2, attempt1);

        // Day 1 + 12h: new attempt is locked for 3 days (until Day 4)
        RetryLockEvaluator.LockEvaluation evalAttempt2 = RetryLockEvaluator.evaluate(
                attempt2, history, approval, 3, 2, day1.plusHours(12));
        assertFalse(evalAttempt2.overrideActive());
        assertTrue(evalAttempt2.locked());
        assertFalse(evalAttempt2.canAttempt());
        assertEquals(3, evalAttempt2.retryDaysLeft());

        // Old attempt1 also no longer has active override
        RetryLockEvaluator.LockEvaluation evalAttempt1 = RetryLockEvaluator.evaluate(
                attempt1, history, approval, 3, 2, day1.plusHours(12));
        assertFalse(evalAttempt1.overrideActive());
    }

    @Test
    void servicesAndAdminController_enforceLockAfterOverrideExpires() {
        LocalDateTime now = LocalDateTime.now();
        // Attempt ended 2d 12h ago (within 3-day lock); override was approved 2d 6h ago (expired for 2-day window)
        LocalDateTime attemptEnd = now.minusDays(2).minusHours(12);
        LocalDateTime approvedAt = now.minusDays(2).minusHours(6);

        ExamAttempt expiredOverrideAttempt = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.FAILED)
                .retryOverrideApproved(true)
                .createdAt(attemptEnd.minusMinutes(20))
                .endTime(attemptEnd)
                .build();

        ApprovalRequest expiredApproval = ApprovalRequest.builder()
                .id("ovr-expired")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .requestedAt(approvedAt.minusMinutes(5))
                .resolvedAt(approvedAt)
                .createdAt(approvedAt.minusMinutes(5))
                .build();

        when(userRepository.findByUsername("cand.test")).thenReturn(Optional.of(candidate));
        when(userRepository.findByRole(UserRole.ROLE_CANDIDATE)).thenReturn(List.of(candidate));
        when(examRepository.findById(examId)).thenReturn(Optional.of(exam));
        when(examRepository.findByStatus(ExamStatus.ACTIVE)).thenReturn(List.of(exam));
        when(attemptRepository.findByCandidateIdOrderByCreatedAtDesc(candidateId))
                .thenReturn(List.of(expiredOverrideAttempt));
        when(attemptRepository.findAllByOrderByCreatedAtDesc())
                .thenReturn(List.of(expiredOverrideAttempt));
        when(approvalRepository.findFirstByTypeAndTargetIdAndStatusOrderByResolvedAtDesc(
                "CANDIDATE_UNLOCK", candidateId + ":" + examId, "APPROVED"))
                .thenReturn(Optional.of(expiredApproval));
        when(approvalRepository.findAll()).thenReturn(List.of(expiredApproval));

        // 1. AttemptService.startExam must block starting and report 3 day(s) remaining
        StartExamRequestDTO startReq = new StartExamRequestDTO();
        startReq.setExamId(examId);
        BadRequestException startEx = assertThrows(BadRequestException.class, () -> attemptService.startExam(startReq, "cand.test"));
        assertTrue(startEx.getMessage().contains("3 day(s) remaining"), "Unexpected message: " + startEx.getMessage());

        // 2. CandidateService.getMyAttempts must report canAttempt=false and retryDaysLeft=3
        List<AttemptHistoryResponseDTO> history = candidateService.getMyAttempts("cand.test");
        assertEquals(1, history.size());
        assertFalse(Boolean.TRUE.equals(history.get(0).getCanAttempt()));
        assertEquals(3, history.get(0).getRetryDaysLeft());

        // 3. AdminController.getCandidates must report locked=true and LOCKED status
        ResponseEntity<ApiResponse<Map<String, Object>>> adminRes = adminController.getCandidates(
                null, null, null, null, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) adminRes.getBody().getData().get("rows");
        assertEquals(1, rows.size());
        assertEquals(true, rows.get(0).get("locked"));
        assertEquals("LOCKED", rows.get(0).get("overrideLockStatus"));
        assertEquals(false, rows.get(0).get("retryOverrideApproved"));
    }

    @Test
    void servicesAndAdminController_allowAttemptWhileOverrideWindowIsActive() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime attemptEnd = now.minusDays(1).minusHours(12);
        LocalDateTime approvedAt = now.minusHours(12); // within 2-day override

        ExamAttempt activeOverrideAttempt = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.FAILED)
                .retryOverrideApproved(true)
                .createdAt(attemptEnd.minusMinutes(20))
                .endTime(attemptEnd)
                .build();

        ApprovalRequest activeApproval = ApprovalRequest.builder()
                .id("ovr-active")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .requestedAt(approvedAt.minusMinutes(5))
                .resolvedAt(approvedAt)
                .createdAt(approvedAt.minusMinutes(5))
                .build();

        Question q = Question.builder()
                .id(UUID.randomUUID())
                .exam(exam)
                .questionText("Q1")
                .optionA("A").optionB("B").optionC("C").optionD("D")
                .correctOption("A")
                .difficulty("EASY")
                .isActive(true)
                .build();

        when(userRepository.findByUsername("cand.test")).thenReturn(Optional.of(candidate));
        when(userRepository.findByRole(UserRole.ROLE_CANDIDATE)).thenReturn(List.of(candidate));
        when(examRepository.findById(examId)).thenReturn(Optional.of(exam));
        when(examRepository.findByStatus(ExamStatus.ACTIVE)).thenReturn(List.of(exam));
        when(attemptRepository.findByCandidateIdOrderByCreatedAtDesc(candidateId))
                .thenReturn(List.of(activeOverrideAttempt));
        when(attemptRepository.findAllByOrderByCreatedAtDesc())
                .thenReturn(List.of(activeOverrideAttempt));
        when(approvalRepository.findFirstByTypeAndTargetIdAndStatusOrderByResolvedAtDesc(
                "CANDIDATE_UNLOCK", candidateId + ":" + examId, "APPROVED"))
                .thenReturn(Optional.of(activeApproval));
        when(approvalRepository.findAll()).thenReturn(List.of(activeApproval));
        when(questionRepository.findByExamIdAndIsActiveTrue(examId)).thenReturn(List.of(q));
        when(attemptRepository.save(any(ExamAttempt.class))).thenAnswer(inv -> {
            ExamAttempt a = inv.getArgument(0);
            if (a.getId() == null) a.setId(UUID.randomUUID());
            return a;
        });

        // 1. CandidateService reports unlocked
        List<AttemptHistoryResponseDTO> history = candidateService.getMyAttempts("cand.test");
        assertEquals(1, history.size());
        assertTrue(Boolean.TRUE.equals(history.get(0).getCanAttempt()));
        assertEquals(0, history.get(0).getRetryDaysLeft());

        // 2. AdminController reports OVERRIDE_APPROVED and unlocked
        ResponseEntity<ApiResponse<Map<String, Object>>> adminRes = adminController.getCandidates(
                null, null, null, null, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) adminRes.getBody().getData().get("rows");
        assertEquals(1, rows.size());
        assertEquals(false, rows.get(0).get("locked"));
        assertEquals("OVERRIDE_APPROVED", rows.get(0).get("overrideLockStatus"));
        assertEquals(true, rows.get(0).get("retryOverrideApproved"));

        // 3. AttemptService allows starting new attempt
        StartExamRequestDTO startReq = new StartExamRequestDTO();
        startReq.setExamId(examId);
        StartExamResponseDTO startRes = attemptService.startExam(startReq, "cand.test");
        assertNotNull(startRes.getAttemptId());
    }

    @Test
    void attemptService_handlesMultipleApprovalsAndNullResolvedAtSafely() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime attemptEnd = now.minusDays(2).minusHours(12);
        LocalDateTime expiredApprovedAt = now.minusDays(2).minusHours(6);

        ExamAttempt attempt = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.FAILED)
                .retryOverrideApproved(true)
                .createdAt(attemptEnd.minusMinutes(20))
                .endTime(attemptEnd)
                .build();

        // Simulates a legacy row with null resolvedAt (which PostgreSQL ORDER BY resolved_at DESC NULLS FIRST puts first)
        ApprovalRequest nullResolvedLegacy = ApprovalRequest.builder()
                .id("ovr-null-resolved")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .requestedAt(now.minusDays(5))
                .resolvedAt(null)
                .createdAt(now.minusDays(5))
                .build();

        ApprovalRequest olderResolvedExpired = ApprovalRequest.builder()
                .id("ovr-resolved-expired")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .requestedAt(expiredApprovedAt.minusMinutes(5))
                .resolvedAt(expiredApprovedAt)
                .createdAt(expiredApprovedAt.minusMinutes(5))
                .build();

        when(userRepository.findByUsername("cand.test")).thenReturn(Optional.of(candidate));
        when(examRepository.findById(examId)).thenReturn(Optional.of(exam));
        when(attemptRepository.findByCandidateIdOrderByCreatedAtDesc(candidateId))
                .thenReturn(List.of(attempt));
        when(approvalRepository.findByTypeAndTargetIdAndStatus(
                "CANDIDATE_UNLOCK", candidateId + ":" + examId, "APPROVED"))
                .thenReturn(List.of(nullResolvedLegacy, olderResolvedExpired));
        when(approvalRepository.findFirstByTypeAndTargetIdAndStatusOrderByResolvedAtDesc(
                "CANDIDATE_UNLOCK", candidateId + ":" + examId, "APPROVED"))
                .thenReturn(Optional.of(nullResolvedLegacy));

        StartExamRequestDTO startReq = new StartExamRequestDTO();
        startReq.setExamId(examId);
        assertThrows(BadRequestException.class, () -> attemptService.startExam(startReq, "cand.test"));
    }

    @Test
    void servicesAndAdminController_enforceReappliedLockWhenAbandonedInProgressAttemptExistsAfterOverrideExpires() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime day0End = now.minusDays(2).minusHours(12);
        LocalDateTime approvedAt = now.minusDays(2).minusHours(6);

        ExamAttempt completedAttempt = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.FAILED)
                .retryOverrideApproved(true)
                .createdAt(day0End.minusMinutes(25))
                .endTime(day0End)
                .build();

        ExamAttempt abandonedInProgressAttempt = ExamAttempt.builder()
                .id(UUID.randomUUID())
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.IN_PROGRESS)
                .retryOverrideApproved(false)
                .createdAt(approvedAt.plusHours(4))
                .startTime(approvedAt.plusHours(4))
                .build();

        ApprovalRequest expiredApproval = ApprovalRequest.builder()
                .id("ovr-abandoned")
                .type("CANDIDATE_UNLOCK")
                .targetId(candidateId + ":" + examId)
                .status("APPROVED")
                .requestedAt(approvedAt.minusMinutes(5))
                .resolvedAt(approvedAt)
                .createdAt(approvedAt.minusMinutes(5))
                .build();

        when(userRepository.findByUsername("cand.test")).thenReturn(Optional.of(candidate));
        when(userRepository.findByRole(UserRole.ROLE_CANDIDATE)).thenReturn(List.of(candidate));
        when(examRepository.findById(examId)).thenReturn(Optional.of(exam));
        when(examRepository.findByStatus(ExamStatus.ACTIVE)).thenReturn(List.of(exam));
        when(attemptRepository.findByCandidateIdOrderByCreatedAtDesc(candidateId))
                .thenReturn(List.of(abandonedInProgressAttempt, completedAttempt));
        when(attemptRepository.findAllByOrderByCreatedAtDesc())
                .thenReturn(List.of(abandonedInProgressAttempt, completedAttempt));
        when(approvalRepository.findByTypeAndTargetIdAndStatus(
                "CANDIDATE_UNLOCK", candidateId + ":" + examId, "APPROVED"))
                .thenReturn(List.of(expiredApproval));
        when(approvalRepository.findAll()).thenReturn(List.of(expiredApproval));

        StartExamRequestDTO startReq = new StartExamRequestDTO();
        startReq.setExamId(examId);
        assertThrows(BadRequestException.class, () -> attemptService.startExam(startReq, "cand.test"));

        List<AttemptHistoryResponseDTO> history = candidateService.getMyAttempts("cand.test");
        assertEquals(2, history.size());
        assertFalse(Boolean.TRUE.equals(history.get(0).getCanAttempt()));
        assertFalse(Boolean.TRUE.equals(history.get(1).getCanAttempt()));

        ResponseEntity<ApiResponse<Map<String, Object>>> adminRes = adminController.getCandidates(
                null, null, null, null, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) adminRes.getBody().getData().get("rows");
        assertEquals(2, rows.size());
        assertTrue(rows.stream().allMatch(r -> Boolean.TRUE.equals(r.get("locked"))));
        assertTrue(rows.stream().allMatch(r -> "LOCKED".equals(r.get("overrideLockStatus"))));
    }
}

