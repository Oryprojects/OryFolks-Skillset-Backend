package com.oryfolks.certify.service;

import com.oryfolks.certify.controller.ExamController;
import com.oryfolks.certify.dto.AnswerSubmission;
import com.oryfolks.certify.dto.ApiResponse;
import com.oryfolks.certify.dto.StartExamRequestDTO;
import com.oryfolks.certify.entity.*;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.exception.BadRequestException;
import com.oryfolks.certify.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class AttemptExitTerminationTest {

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

    private AttemptService attemptService;

    @InjectMocks
    private ExamController examController;

    private UUID examId;
    private UUID attemptId;
    private User candidate;
    private Exam exam;
    private ExamAttempt inProgressAttempt;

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
        ReflectionTestUtils.setField(attemptService, "overrideLockDurationDays", 1);

        examId = UUID.randomUUID();
        attemptId = UUID.randomUUID();
        candidate = User.builder()
                .id(UUID.randomUUID())
                .username("candidate1")
                .fullName("Candidate One")
                .role(UserRole.ROLE_CANDIDATE)
                .build();

        exam = Exam.builder()
                .id(examId)
                .title("Java Proctored Exam")
                .stack("Java")
                .status(ExamStatus.ACTIVE)
                .totalMarks(100)
                .passMark(60)
                .build();

        inProgressAttempt = ExamAttempt.builder()
                .id(attemptId)
                .candidate(candidate)
                .exam(exam)
                .resultStatus(ResultStatus.IN_PROGRESS)
                .startTime(LocalDateTime.now().minusMinutes(5))
                .build();
    }

    @Test
    void startExam_terminatesAbandonedInProgressAttemptInsteadOfReopening() {
        when(userRepository.findByUsername("candidate1")).thenReturn(Optional.of(candidate));
        when(examRepository.findById(examId)).thenReturn(Optional.of(exam));
        when(attemptRepository.findByCandidateIdOrderByCreatedAtDesc(candidate.getId()))
                .thenReturn(List.of(inProgressAttempt));
        when(examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attemptId))
                .thenReturn(List.of());
        when(questionRepository.findByExamId(examId)).thenReturn(List.of());
        when(answerRepository.findByAttemptId(attemptId)).thenReturn(List.of());
        when(examViolationRepository.countByAttemptId(attemptId)).thenReturn(0L);

        StartExamRequestDTO req = new StartExamRequestDTO();
        req.setExamId(examId);

        BadRequestException ex = assertThrows(
                BadRequestException.class,
                () -> attemptService.startExam(req, "candidate1")
        );

        assertTrue(ex.getMessage().toLowerCase().contains("terminated"));
        assertEquals(ResultStatus.TERMINATED, inProgressAttempt.getResultStatus());
        assertNotNull(inProgressAttempt.getEndTime());
        verify(attemptRepository).save(inProgressAttempt);

        ArgumentCaptor<ExamViolation> violationCaptor = ArgumentCaptor.forClass(ExamViolation.class);
        verify(examViolationRepository).save(violationCaptor.capture());
        assertEquals("SESSION_ABANDONED", violationCaptor.getValue().getType());
    }

    @Test
    void saveAnswer_rejectsTerminatedAttemptInService() {
        inProgressAttempt.setResultStatus(ResultStatus.TERMINATED);
        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(inProgressAttempt));

        AnswerSubmission submission = new AnswerSubmission();
        submission.setQuestionId(UUID.randomUUID());
        submission.setSelectedOption("A");

        assertThrows(BadRequestException.class, () -> attemptService.saveAnswer(attemptId, submission));
        verify(answerRepository, never()).save(any());
    }

    @Test
    void handleBeacon_withTerminateTrue_terminatesAttemptAndRecordsViolation() {
        UUID qId = UUID.randomUUID();
        Question question = Question.builder()
                .id(qId)
                .exam(exam)
                .correctOption("A")
                .difficulty("EASY")
                .build();

        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(inProgressAttempt));
        when(questionRepository.findById(qId)).thenReturn(Optional.of(question));
        when(answerRepository.findByAttemptIdAndQuestionId(attemptId, qId)).thenReturn(Optional.empty());
        when(examViolationRepository.countByAttemptId(attemptId)).thenReturn(0L);
        when(examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attemptId)).thenReturn(List.of());
        when(questionRepository.findByExamId(examId)).thenReturn(List.of(question));

        Answer savedAns = Answer.builder().attempt(inProgressAttempt).question(question).selectedOption("A").build();
        when(answerRepository.findByAttemptId(attemptId)).thenReturn(List.of(savedAns));

        String payload = String.format(
                "{\"answers\":[{\"questionId\":\"%s\",\"selectedOption\":\"A\"}],\"remainingSeconds\":900,\"terminate\":true,\"reason\":\"TAB_CLOSED\"}",
                qId
        );

        ResponseEntity<ApiResponse<String>> res = examController.handleBeacon(attemptId, payload);

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals(ResultStatus.TERMINATED, inProgressAttempt.getResultStatus());
        assertNotNull(inProgressAttempt.getEndTime());
        verify(answerRepository).save(any(Answer.class));
        verify(attemptRepository).save(inProgressAttempt);

        ArgumentCaptor<ExamViolation> violationCaptor = ArgumentCaptor.forClass(ExamViolation.class);
        verify(examViolationRepository).save(violationCaptor.capture());
        assertEquals("TAB_CLOSED", violationCaptor.getValue().getType());
    }

    @Test
    void handleBeacon_withoutTerminate_keepsAttemptInProgress() {
        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(inProgressAttempt));

        String payload = "{\"answers\":[],\"remainingSeconds\":900}";
        ResponseEntity<ApiResponse<String>> res = examController.handleBeacon(attemptId, payload);

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals(ResultStatus.IN_PROGRESS, inProgressAttempt.getResultStatus());
        verify(examViolationRepository, never()).save(any());
        verify(attemptRepository).save(inProgressAttempt);
    }

    @Test
    void terminateAttempt_withCandidateExitReason_terminatesImmediately() {
        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(inProgressAttempt));
        when(examViolationRepository.countByAttemptId(attemptId)).thenReturn(0L);
        when(examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attemptId)).thenReturn(List.of());
        when(questionRepository.findByExamId(examId)).thenReturn(List.of());
        when(answerRepository.findByAttemptId(attemptId)).thenReturn(List.of());

        ResponseEntity<ApiResponse<String>> res = examController.terminateAttempt(
                attemptId,
                Map.of("reason", "CANDIDATE_EXIT")
        );

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals(ResultStatus.TERMINATED, inProgressAttempt.getResultStatus());

        ArgumentCaptor<ExamViolation> violationCaptor = ArgumentCaptor.forClass(ExamViolation.class);
        verify(examViolationRepository).save(violationCaptor.capture());
        assertEquals("CANDIDATE_EXIT", violationCaptor.getValue().getType());
    }

    @Test
    void getRunnerData_forTerminatedAttempt_returnsEmptyQuestions() {
        inProgressAttempt.setResultStatus(ResultStatus.TERMINATED);
        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(inProgressAttempt));

        ResponseEntity<ApiResponse<Map<String, Object>>> res = examController.getRunnerData(attemptId);

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertNotNull(res.getBody());
        Map<String, Object> data = res.getBody().getData();
        assertEquals("TERMINATED", data.get("resultStatus"));
        assertTrue(((List<?>) data.get("sections")).isEmpty());
        assertTrue(((Map<?, ?>) data.get("answers")).isEmpty());
    }

    @Test
    void saveAnswer_rejectsTerminatedAttemptInController() {
        inProgressAttempt.setResultStatus(ResultStatus.TERMINATED);
        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(inProgressAttempt));

        AnswerSubmission submission = new AnswerSubmission();
        submission.setQuestionId(UUID.randomUUID());
        submission.setSelectedOption("B");

        ResponseEntity<ApiResponse<Map<String, Object>>> res = examController.saveAnswer(attemptId, submission);
        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        verify(answerRepository, never()).save(any());
    }
}

