package com.oryfolks.certify.service;

import com.oryfolks.certify.controller.AdminExamController;
import com.oryfolks.certify.controller.AdminQuestionController;
import com.oryfolks.certify.controller.ApprovalsController;
import com.oryfolks.certify.dto.StartExamRequestDTO;
import com.oryfolks.certify.entity.ApprovalRequest;
import com.oryfolks.certify.entity.Exam;
import com.oryfolks.certify.entity.Question;
import com.oryfolks.certify.entity.User;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.exception.BadRequestException;
import com.oryfolks.certify.repository.*;
import com.oryfolks.certify.response.ApiResponse;
import com.oryfolks.certify.util.AdminUserHelper;
import com.oryfolks.certify.util.ExamPoolEvaluator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class ExamPoolAutoDeactivationTest {

    @Mock private ExamRepository examRepository;
    @Mock private QuestionRepository questionRepository;
    @Mock private AccessAuditLogRepository auditLogRepository;
    @Mock private ApprovalRequestRepository approvalRepository;
    @Mock private ExamAttemptRepository attemptRepository;
    @Mock private UserRepository userRepository;
    @Mock private AttemptAnswerRepository attemptAnswerRepository;
    @Mock private IntegrityViolationRepository integrityViolationRepository;
    @Mock private AnswerRepository answerRepository;
    @Mock private ExamAttemptQuestionRepository examAttemptQuestionRepository;
    @Mock private StorageService storageService;
    @Mock private CompetencyBandRepository competencyBandRepository;
    @Mock private ExamViolationRepository examViolationRepository;
    @Mock private AdminUserHelper adminUserHelper;

    private ExamPoolStatusService examPoolStatusService;
    private AdminQuestionController adminQuestionController;
    private AdminExamController adminExamController;
    private ApprovalsController approvalsController;
    private ExamService examService;
    private AttemptService attemptService;

    private UUID examId;
    private Exam exam;
    private List<Question> questionBank;

    @BeforeEach
    void setUp() {
        when(adminUserHelper.resolveAdminName(any())).thenReturn("Admin");
        when(examRepository.save(any(Exam.class))).thenAnswer(inv -> inv.getArgument(0));
        when(questionRepository.save(any(Question.class))).thenAnswer(inv -> inv.getArgument(0));
        when(approvalRepository.save(any(ApprovalRequest.class))).thenAnswer(inv -> inv.getArgument(0));

        examPoolStatusService = new ExamPoolStatusService();
        ReflectionTestUtils.setField(examPoolStatusService, "examRepository", examRepository);
        ReflectionTestUtils.setField(examPoolStatusService, "questionRepository", questionRepository);
        ReflectionTestUtils.setField(examPoolStatusService, "auditLogRepository", auditLogRepository);

        adminQuestionController = new AdminQuestionController();
        ReflectionTestUtils.setField(adminQuestionController, "questionRepository", questionRepository);
        ReflectionTestUtils.setField(adminQuestionController, "examRepository", examRepository);
        ReflectionTestUtils.setField(adminQuestionController, "auditLogRepository", auditLogRepository);
        ReflectionTestUtils.setField(adminQuestionController, "adminUserHelper", adminUserHelper);
        ReflectionTestUtils.setField(adminQuestionController, "examAttemptQuestionRepository", examAttemptQuestionRepository);
        ReflectionTestUtils.setField(adminQuestionController, "attemptAnswerRepository", attemptAnswerRepository);
        ReflectionTestUtils.setField(adminQuestionController, "answerRepository", answerRepository);
        ReflectionTestUtils.setField(adminQuestionController, "examPoolStatusService", examPoolStatusService);

        adminExamController = new AdminExamController();
        ReflectionTestUtils.setField(adminExamController, "examRepository", examRepository);
        ReflectionTestUtils.setField(adminExamController, "questionRepository", questionRepository);
        ReflectionTestUtils.setField(adminExamController, "approvalRepository", approvalRepository);
        ReflectionTestUtils.setField(adminExamController, "auditLogRepository", auditLogRepository);
        ReflectionTestUtils.setField(adminExamController, "adminUserHelper", adminUserHelper);
        ReflectionTestUtils.setField(adminExamController, "examPoolStatusService", examPoolStatusService);

        approvalsController = new ApprovalsController();
        ReflectionTestUtils.setField(approvalsController, "approvalRepository", approvalRepository);
        ReflectionTestUtils.setField(approvalsController, "examRepository", examRepository);
        ReflectionTestUtils.setField(approvalsController, "questionRepository", questionRepository);
        ReflectionTestUtils.setField(approvalsController, "auditLogRepository", auditLogRepository);
        ReflectionTestUtils.setField(approvalsController, "adminUserHelper", adminUserHelper);
        ReflectionTestUtils.setField(approvalsController, "examPoolStatusService", examPoolStatusService);

        examService = new ExamService(examRepository, questionRepository);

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

        examId = UUID.randomUUID();
        exam = Exam.builder()
                .id(examId)
                .title("Java Pool Certification")
                .stack("Java")
                .durationMinutes(30)
                .questionPool(15)
                .perAttempt(15)
                .passMark(60)
                .totalMarks(100)
                .difficultyMode("MANUAL")
                .beginnerPct(60)     // 9 Beginner required
                .intermediatePct(20) // 3 Intermediate required
                .advancedPct(20)     // 3 Advanced required
                .status(ExamStatus.ACTIVE)
                .build();

        questionBank = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            questionBank.add(buildQuestion("EASY", true));
        }
        for (int i = 0; i < 3; i++) {
            questionBank.add(buildQuestion("MEDIUM", true));
        }
        for (int i = 0; i < 3; i++) {
            questionBank.add(buildQuestion("HARD", true));
        }

        when(examRepository.findById(examId)).thenReturn(Optional.of(exam));
        when(examRepository.findAll()).thenReturn(List.of(exam));
        when(questionRepository.findByExamId(examId)).thenAnswer(inv -> new ArrayList<>(questionBank));
        when(questionRepository.findByExamIdAndIsActiveTrue(examId)).thenAnswer(inv ->
                questionBank.stream().filter(ExamPoolEvaluator::isQuestionActive).toList());
    }

    private Question buildQuestion(String difficulty, boolean active) {
        return Question.builder()
                .id(UUID.randomUUID())
                .exam(exam)
                .stack("Java")
                .questionText("Sample Q")
                .difficulty(difficulty)
                .marks(1)
                .correctOption("A")
                .optionA("A").optionB("B").optionC("C").optionD("D")
                .isActive(active)
                .status(active ? "ACTIVE" : "INACTIVE")
                .build();
    }

    @Test
    void deletingQuestionBelowPoolOrDifficultyRequirement_autoDeactivatesActiveExam() {
        Question beginnerToDelete = questionBank.get(0);
        when(questionRepository.findById(beginnerToDelete.getId())).thenReturn(Optional.of(beginnerToDelete));
        org.mockito.Mockito.doAnswer(inv -> {
            questionBank.remove(beginnerToDelete);
            return null;
        }).when(questionRepository).delete(beginnerToDelete);

        ResponseEntity<ApiResponse<Map<String, Boolean>>> res = adminQuestionController.deleteQuestion(
                beginnerToDelete.getId(), () -> "admin");
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals(ExamStatus.INACTIVE, exam.getStatus());
    }

    @Test
    void makingQuestionInactiveViaBulkOrSingleEdit_autoDeactivatesActiveExamEvenIfTotalCountMatches() {
        // Deactivate 1 Beginner question and add 1 extra Intermediate question so total = 15 but Beginner = 8 (< 9)
        Question beginner = questionBank.get(0);
        questionBank.add(buildQuestion("MEDIUM", true));
        when(questionRepository.findById(beginner.getId())).thenReturn(Optional.of(beginner));

        Map<String, Object> body = new HashMap<>();
        body.put("ids", List.of(beginner.getId().toString()));
        body.put("patch", Map.of("status", "INACTIVE"));

        ResponseEntity<ApiResponse<Map<String, Object>>> res = adminQuestionController.bulkUpdate(body, () -> "admin");
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals(ExamStatus.INACTIVE, exam.getStatus());

        @SuppressWarnings("unchecked")
        List<String> deactivated = (List<String>) res.getBody().getData().get("deactivatedExams");
        assertTrue(deactivated.contains("Java Pool Certification"));
    }

    @Test
    void insufficientBeginnerCount_blocksActivationAcrossAllEndpoints_andAllowsOnceRestored() {
        // Replace 1 Beginner with 1 Medium -> total active = 15 (meets poolSize 15), but Beginner = 8 (< 9)
        questionBank.get(0).setIsActive(false);
        questionBank.get(0).setStatus("INACTIVE");
        questionBank.add(buildQuestion("MEDIUM", true));
        exam.setStatus(ExamStatus.INACTIVE);

        // 1. AdminExamController.requestActivation blocks
        ResponseEntity<ApiResponse<Map<String, Object>>> activateRes = adminExamController.requestActivation(
                examId, Map.of(), () -> "admin");
        assertEquals(HttpStatus.BAD_REQUEST, activateRes.getStatusCode());
        assertTrue(activateRes.getBody().getMessage().contains("Beginner requires 9"));

        // 2. ApprovalsController.approve blocks even if pending approval already existed
        ApprovalRequest pending = ApprovalRequest.builder()
                .id("apr-1")
                .type("EXAM_ACTIVATE")
                .targetId(examId.toString())
                .status("PENDING")
                .build();
        when(approvalRepository.findById("apr-1")).thenReturn(Optional.of(pending));
        RuntimeException approveEx = assertThrows(RuntimeException.class,
                () -> approvalsController.approve("apr-1", Map.of(), () -> "admin"));
        assertTrue(approveEx.getMessage().contains("Beginner requires 9"));

        // 3. ExamService.updateExamStatus blocks
        assertThrows(BadRequestException.class, () -> examService.updateExamStatus(examId, "ACTIVE"));

        // 4. Restore the missing Beginner question -> all activation paths succeed
        questionBank.get(0).setIsActive(true);
        questionBank.get(0).setStatus("ACTIVE");
        when(approvalRepository.findFirstByTargetIdAndStatus(examId.toString(), "PENDING"))
                .thenReturn(Optional.empty());

        ResponseEntity<ApiResponse<Map<String, Object>>> okRes = adminExamController.requestActivation(
                examId, Map.of(), () -> "admin");
        assertEquals(HttpStatus.OK, okRes.getStatusCode());

        approvalsController.approve("apr-1", Map.of(), () -> "admin");
        assertEquals(ExamStatus.ACTIVE, exam.getStatus());
    }

    @Test
    void startExam_and_getExams_autoDeactivateExamLeftActiveWithInsufficientBeginnerQuestions() {
        // Leave exam ACTIVE in DB even though only 8 Beginner questions are active
        questionBank.get(0).setIsActive(false);
        questionBank.get(0).setStatus("INACTIVE");

        User candidate = User.builder()
                .id(UUID.randomUUID())
                .username("cand1")
                .fullName("Candidate One")
                .role(UserRole.ROLE_CANDIDATE)
                .build();
        when(userRepository.findByUsername("cand1")).thenReturn(Optional.of(candidate));
        when(attemptRepository.findByCandidateIdOrderByCreatedAtDesc(candidate.getId())).thenReturn(List.of());

        StartExamRequestDTO req = new StartExamRequestDTO();
        req.setExamId(examId);
        BadRequestException ex = assertThrows(BadRequestException.class, () -> attemptService.startExam(req, "cand1"));
        assertTrue(ex.getMessage().contains("Beginner requires 9"));
        assertEquals(ExamStatus.INACTIVE, exam.getStatus());

        // Re-set ACTIVE to verify getExams listing also reconciles to INACTIVE
        exam.setStatus(ExamStatus.ACTIVE);
        ResponseEntity<ApiResponse<Map<String, Object>>> listRes = adminExamController.getExams(null, null, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) listRes.getBody().getData().get("rows");
        assertEquals(1, rows.size());
        assertEquals("INACTIVE", rows.get(0).get("status"));
        assertEquals(false, rows.get(0).get("isActivationEligible"));
        assertEquals(ExamStatus.INACTIVE, exam.getStatus());
    }

    @Test
    void createExam_neverDefaultsNewExamWithZeroQuestionsToActive() {
        Exam newExam = Exam.builder()
                .title("Brand New Exam")
                .stack("Java")
                .durationMinutes(30)
                .questionPool(10)
                .perAttempt(10)
                .passMark(60)
                .difficultyMode("NONE")
                .status(null)
                .build();

        ResponseEntity<ApiResponse<Exam>> res = adminExamController.createExam(newExam, () -> "admin");
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertNotEquals(ExamStatus.ACTIVE, res.getBody().getData().getStatus());
    }

    @Test
    void whenAvailableQuestionsExceedPoolSize_poolSizeUpdatesToMatchAvailable() {
        // Start with 15 active questions and poolSize = 15, then add 2 more active questions (17 total)
        questionBank.add(buildQuestion("EASY", true));
        questionBank.add(buildQuestion("MEDIUM", true));

        ResponseEntity<ApiResponse<Map<String, Object>>> listRes = adminExamController.getExams(null, null, null);
        assertEquals(HttpStatus.OK, listRes.getStatusCode());
        assertEquals(17, exam.getQuestionPool());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) listRes.getBody().getData().get("rows");
        assertEquals(17, rows.get(0).get("questionPoolSize"));
        assertEquals(17L, rows.get(0).get("currentQuestionCount"));
    }
}

