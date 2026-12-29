package com.oryfolks.certify.service;

import com.oryfolks.certify.controller.AdminController;
import com.oryfolks.certify.controller.ExamController;
import com.oryfolks.certify.dto.ApiResponse;
import com.oryfolks.certify.entity.*;
import com.oryfolks.certify.enums.CompetencyLevel;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.repository.*;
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

import java.security.Principal;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class CompetencyBandCalculationTest {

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
    @Mock private SectionRepository sectionRepository;
    @Mock private GovernanceSettingRepository governanceSettingRepository;
    @Mock private ExamService examService;
    @Mock private AccessAuditLogRepository auditLogRepository;
    @Mock private AIFlagRepository aiFlagRepository;
    @Mock private RecordingSessionRepository recordingSessionRepository;
    @Mock private com.oryfolks.certify.util.AdminUserHelper adminUserHelper;

    @InjectMocks
    private ExamController examController;

    private AdminController adminController;
    private List<CompetencyBand> defaultBands;

    @BeforeEach
    void setUp() {
        defaultBands = AttemptService.getDefaultCompetencyBands();

        adminController = new AdminController();
        ReflectionTestUtils.setField(adminController, "attemptRepository", attemptRepository);
        ReflectionTestUtils.setField(adminController, "competencyBandRepository", competencyBandRepository);
        ReflectionTestUtils.setField(adminController, "attemptAnswerRepository", attemptAnswerRepository);
        ReflectionTestUtils.setField(adminController, "answerRepository", answerRepository);
        ReflectionTestUtils.setField(adminController, "examAttemptQuestionRepository", examAttemptQuestionRepository);
        ReflectionTestUtils.setField(adminController, "questionRepository", questionRepository);
        ReflectionTestUtils.setField(adminController, "sectionRepository", sectionRepository);
        ReflectionTestUtils.setField(adminController, "auditLogRepository", auditLogRepository);
        ReflectionTestUtils.setField(adminController, "adminUserHelper", adminUserHelper);
    }

    @Test
    void scoreOf94WithPassMark60AndDefaultBandsAssignsL1() {
        // Reproduces bug report: 94/100 with L1 configured as 90-100 must assign L1 (not L2)
        assertEquals(CompetencyLevel.L1, AttemptService.calculateLevel(94, 60, defaultBands));
        assertEquals(CompetencyLevel.L1, AttemptService.calculateLevel(94, 70, defaultBands));
    }

    @Test
    void exactInclusiveThresholdsWithDefaultBandsAssignCorrectLevels() {
        int passMark = 60;

        // L1: 90 - 100
        assertEquals(CompetencyLevel.L1, AttemptService.calculateLevel(100, passMark, defaultBands));
        assertEquals(CompetencyLevel.L1, AttemptService.calculateLevel(90, passMark, defaultBands));

        // L2: 75 - 89
        assertEquals(CompetencyLevel.L2, AttemptService.calculateLevel(89, passMark, defaultBands));
        assertEquals(CompetencyLevel.L2, AttemptService.calculateLevel(75, passMark, defaultBands));

        // L3: 60 - 74
        assertEquals(CompetencyLevel.L3, AttemptService.calculateLevel(74, passMark, defaultBands));
        assertEquals(CompetencyLevel.L3, AttemptService.calculateLevel(60, passMark, defaultBands));

        // Below passMark still assigns configured L4/L5 bands (including 0 -> L5)
        assertEquals(CompetencyLevel.L4, AttemptService.calculateLevel(59, passMark, defaultBands));
        assertEquals(CompetencyLevel.L4, AttemptService.calculateLevel(40, passMark, defaultBands));
        assertEquals(CompetencyLevel.L5, AttemptService.calculateLevel(39, passMark, defaultBands));
        assertEquals(CompetencyLevel.L5, AttemptService.calculateLevel(0, passMark, defaultBands));
    }

    @Test
    void lowerPassMarkIncludesLowerBandsInclusivelyAtExactThresholds() {
        int passMark = 30;

        assertEquals(CompetencyLevel.L4, AttemptService.calculateLevel(59, passMark, defaultBands));
        assertEquals(CompetencyLevel.L4, AttemptService.calculateLevel(40, passMark, defaultBands));
        assertEquals(CompetencyLevel.L5, AttemptService.calculateLevel(39, passMark, defaultBands));
        assertEquals(CompetencyLevel.L5, AttemptService.calculateLevel(30, passMark, defaultBands));
        assertEquals(CompetencyLevel.L5, AttemptService.calculateLevel(29, passMark, defaultBands));
        assertEquals(CompetencyLevel.L5, AttemptService.calculateLevel(0, passMark, defaultBands));
    }

    @Test
    void customConfiguredBandsAssignCorrectLevelsAtExactBoundaries() {
        List<CompetencyBand> customBands = List.of(
                CompetencyBand.builder().levelName(CompetencyLevel.L1).minScore(95).maxScore(100).title("Expert").build(),
                CompetencyBand.builder().levelName(CompetencyLevel.L2).minScore(80).maxScore(94).title("Advanced").build(),
                CompetencyBand.builder().levelName(CompetencyLevel.L3).minScore(65).maxScore(79).title("Intermediate").build(),
                CompetencyBand.builder().levelName(CompetencyLevel.L4).minScore(45).maxScore(64).title("Beginner").build(),
                CompetencyBand.builder().levelName(CompetencyLevel.L5).minScore(0).maxScore(44).title("Needs Training").build()
        );

        int passMark = 45;
        assertEquals(CompetencyLevel.L1, AttemptService.calculateLevel(95, passMark, customBands));
        assertEquals(CompetencyLevel.L2, AttemptService.calculateLevel(94, passMark, customBands));
        assertEquals(CompetencyLevel.L2, AttemptService.calculateLevel(80, passMark, customBands));
        assertEquals(CompetencyLevel.L3, AttemptService.calculateLevel(79, passMark, customBands));
        assertEquals(CompetencyLevel.L3, AttemptService.calculateLevel(65, passMark, customBands));
        assertEquals(CompetencyLevel.L4, AttemptService.calculateLevel(64, passMark, customBands));
        assertEquals(CompetencyLevel.L4, AttemptService.calculateLevel(45, passMark, customBands));
        assertEquals(CompetencyLevel.L5, AttemptService.calculateLevel(44, passMark, customBands));
        assertEquals(CompetencyLevel.L5, AttemptService.calculateLevel(0, passMark, customBands));
    }

    @Test
    void submitAndConfirmDecisionAssignL1WhenCandidateScoresAtExactThreshold90() {
        UUID examId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();

        Exam exam = Exam.builder()
                .id(examId)
                .title("Google Cloud")
                .stack("GCP")
                .status(ExamStatus.ACTIVE)
                .totalMarks(100)
                .passMark(60)
                .perAttempt(10)
                .build();

        User candidate = User.builder()
                .id(UUID.randomUUID())
                .username("m.sathweeka")
                .role(UserRole.ROLE_CANDIDATE)
                .build();

        ExamAttempt attempt = ExamAttempt.builder()
                .id(attemptId)
                .exam(exam)
                .candidate(candidate)
                .resultStatus(ResultStatus.IN_PROGRESS)
                .startTime(LocalDateTime.now().minusMinutes(10))
                .build();

        List<Question> questions = new ArrayList<>();
        List<Answer> savedAnswers = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Question q = Question.builder()
                    .id(UUID.randomUUID())
                    .exam(exam)
                    .difficulty("EASY")
                    .correctOption("A")
                    .build();
            questions.add(q);
            savedAnswers.add(Answer.builder()
                    .id(UUID.randomUUID())
                    .attempt(attempt)
                    .question(q)
                    .selectedOption(i < 9 ? "A" : "B") // 9/10 = 90%
                    .build());
        }

        List<AttemptAnswer> archivedAnswers = savedAnswers.stream()
                .map(a -> AttemptAnswer.builder()
                        .id(UUID.randomUUID())
                        .attempt(attempt)
                        .question(a.getQuestion())
                        .selectedOption(a.getSelectedOption())
                        .build())
                .toList();

        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));
        when(examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attemptId)).thenReturn(List.of());
        when(questionRepository.findByExamId(examId)).thenReturn(questions);
        when(answerRepository.findByAttemptId(attemptId)).thenReturn(savedAnswers);
        when(attemptAnswerRepository.findByAttemptId(attemptId)).thenReturn(archivedAnswers);
        when(competencyBandRepository.findByExamId(examId)).thenReturn(defaultBands);
        when(sectionRepository.findByExamId(examId)).thenReturn(List.of());
        when(attemptRepository.save(any(ExamAttempt.class))).thenAnswer(inv -> inv.getArgument(0));

        ResponseEntity<ApiResponse<ExamAttempt>> submitRes = examController.submitRunnerAttempt(attemptId);
        assertEquals(90, submitRes.getBody().getData().getScore());
        assertEquals(CompetencyLevel.L1, submitRes.getBody().getData().getAssignedLevel());

        ResponseEntity<com.oryfolks.certify.response.ApiResponse<Map<String, Object>>> scoreRes = adminController.getAttemptScore(attemptId);
        assertEquals("L1", scoreRes.getBody().getData().get("level"));

        Principal principal = () -> "admin@oryfolks.com";
        when(adminUserHelper.resolveAdminName(principal)).thenReturn("Admin");
        adminController.confirmDecision(attemptId, Map.of(), principal);
        assertEquals(CompetencyLevel.L1, attempt.getAssignedLevel());
        assertEquals(ResultStatus.PASSED, attempt.getResultStatus());
    }

    @Test
    void zeroScoreAssignsL5WhileMarkingFailOnSubmitScoreAndConfirmDecision() {
        UUID examId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();

        Exam exam = Exam.builder()
                .id(examId)
                .title("JDBC")
                .stack("Java")
                .status(ExamStatus.ACTIVE)
                .totalMarks(100)
                .passMark(60)
                .perAttempt(10)
                .build();

        User candidate = User.builder()
                .id(UUID.randomUUID())
                .username("m.lokesh")
                .fullName("madiri lokesh")
                .role(UserRole.ROLE_CANDIDATE)
                .build();

        ExamAttempt attempt = ExamAttempt.builder()
                .id(attemptId)
                .exam(exam)
                .candidate(candidate)
                .resultStatus(ResultStatus.IN_PROGRESS)
                .startTime(LocalDateTime.now().minusMinutes(10))
                .build();

        Question q = Question.builder()
                .id(UUID.randomUUID())
                .exam(exam)
                .difficulty("EASY")
                .correctOption("A")
                .build();

        Answer wrongAnswer = Answer.builder()
                .id(UUID.randomUUID())
                .attempt(attempt)
                .question(q)
                .selectedOption("B")
                .build();

        AttemptAnswer archivedWrong = AttemptAnswer.builder()
                .id(UUID.randomUUID())
                .attempt(attempt)
                .question(q)
                .selectedOption("B")
                .build();

        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));
        when(examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attemptId)).thenReturn(List.of());
        when(questionRepository.findByExamId(examId)).thenReturn(List.of(q));
        when(answerRepository.findByAttemptId(attemptId)).thenReturn(List.of(wrongAnswer));
        when(attemptAnswerRepository.findByAttemptId(attemptId)).thenReturn(List.of(archivedWrong));
        when(competencyBandRepository.findByExamId(examId)).thenReturn(defaultBands);
        when(sectionRepository.findByExamId(examId)).thenReturn(List.of());
        when(attemptRepository.save(any(ExamAttempt.class))).thenAnswer(inv -> inv.getArgument(0));

        ResponseEntity<ApiResponse<ExamAttempt>> submitRes = examController.submitRunnerAttempt(attemptId);
        assertEquals(0, submitRes.getBody().getData().getScore());
        assertEquals(CompetencyLevel.L5, submitRes.getBody().getData().getAssignedLevel());
        assertEquals(CompetencyLevel.L5, submitRes.getBody().getData().getCompetencyLevel());

        ResponseEntity<com.oryfolks.certify.response.ApiResponse<Map<String, Object>>> scoreRes = adminController.getAttemptScore(attemptId);
        assertEquals("FAIL", scoreRes.getBody().getData().get("autoResult"));
        assertEquals("L5", scoreRes.getBody().getData().get("level"));

        Principal principal = () -> "admin@oryfolks.com";
        when(adminUserHelper.resolveAdminName(principal)).thenReturn("Admin");
        adminController.confirmDecision(attemptId, Map.of(), principal);
        assertEquals(ResultStatus.FAILED, attempt.getResultStatus());
        assertEquals(CompetencyLevel.L5, attempt.getAssignedLevel());
        assertEquals(CompetencyLevel.L5, attempt.getCompetencyLevel());

        // Also simulate an older FAILED DB row with null levels -> getAttemptScore & mapAttemptSummary resolve L5
        attempt.setAssignedLevel(null);
        attempt.setCompetencyLevel(null);
        ResponseEntity<com.oryfolks.certify.response.ApiResponse<Map<String, Object>>> legacyScoreRes = adminController.getAttemptScore(attemptId);
        assertEquals("FAIL", legacyScoreRes.getBody().getData().get("autoResult"));
        assertEquals("L5", legacyScoreRes.getBody().getData().get("level"));

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) ReflectionTestUtils.invokeMethod(adminController, "mapAttemptSummary", attempt);
        assertEquals("FAIL", summary.get("autoResult"));
        assertEquals("FAIL", summary.get("result"));
        assertEquals("L5", summary.get("level"));
    }
}
 