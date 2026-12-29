package com.oryfolks.certify.service;

import com.oryfolks.certify.controller.AdminController;
import com.oryfolks.certify.entity.Exam;
import com.oryfolks.certify.entity.ExamAttempt;
import com.oryfolks.certify.entity.User;
import com.oryfolks.certify.enums.CompetencyLevel;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.enums.ResultPublishStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.repository.*;
import com.oryfolks.certify.response.ApiResponse;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class AdminAttemptStatusTest {

    @Mock private ExamAttemptRepository attemptRepository;
    @Mock private CompetencyBandRepository competencyBandRepository;
    @Mock private AttemptAnswerRepository attemptAnswerRepository;
    @Mock private AnswerRepository answerRepository;
    @Mock private ExamAttemptQuestionRepository examAttemptQuestionRepository;
    @Mock private QuestionRepository questionRepository;
    @Mock private SectionRepository sectionRepository;

    private AdminController adminController;
    private Exam exam;
    private User candidate;

    @BeforeEach
    void setUp() {
        adminController = new AdminController();
        ReflectionTestUtils.setField(adminController, "attemptRepository", attemptRepository);
        ReflectionTestUtils.setField(adminController, "competencyBandRepository", competencyBandRepository);
        ReflectionTestUtils.setField(adminController, "attemptAnswerRepository", attemptAnswerRepository);
        ReflectionTestUtils.setField(adminController, "answerRepository", answerRepository);
        ReflectionTestUtils.setField(adminController, "examAttemptQuestionRepository", examAttemptQuestionRepository);
        ReflectionTestUtils.setField(adminController, "questionRepository", questionRepository);
        ReflectionTestUtils.setField(adminController, "sectionRepository", sectionRepository);

        exam = Exam.builder()
                .id(UUID.randomUUID())
                .title("Core Java")
                .stack("Java")
                .status(ExamStatus.ACTIVE)
                .totalMarks(100)
                .passMark(60)
                .build();

        candidate = User.builder()
                .id(UUID.randomUUID())
                .username("candidate1")
                .fullName("Candidate One")
                .role(UserRole.ROLE_CANDIDATE)
                .build();
    }

    @Test
    void terminatedAttemptExposesTerminatedStatusInSummaryAndScore() {
        UUID attemptId = UUID.randomUUID();
        ExamAttempt terminated = ExamAttempt.builder()
                .id(attemptId)
                .exam(exam)
                .candidate(candidate)
                .score(0)
                .resultStatus(ResultStatus.TERMINATED)
                .resultPublishStatus(ResultPublishStatus.PENDING)
                .adminDecision("NONE")
                .startTime(LocalDateTime.now().minusMinutes(5))
                .endTime(LocalDateTime.now())
                .build();

        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(terminated));
        when(attemptAnswerRepository.findByAttemptId(attemptId)).thenReturn(List.of());
        when(answerRepository.findByAttemptId(attemptId)).thenReturn(List.of());
        when(sectionRepository.findByExamId(exam.getId())).thenReturn(List.of());
        when(examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attemptId)).thenReturn(List.of());
        when(questionRepository.findByExamId(exam.getId())).thenReturn(List.of());

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) ReflectionTestUtils.invokeMethod(
                adminController, "mapAttemptSummary", terminated);

        assertEquals("TERMINATED", summary.get("result"));
        assertEquals("TERMINATED", summary.get("autoResult"));
        assertEquals("TERMINATED", summary.get("rawResultStatus"));
        assertEquals("NA", summary.get("level"));

        ResponseEntity<ApiResponse<Map<String, Object>>> scoreRes = adminController.getAttemptScore(attemptId);
        assertEquals("TERMINATED", scoreRes.getBody().getData().get("autoResult"));
        assertEquals("TERMINATED", scoreRes.getBody().getData().get("resultStatus"));
    }

    @Test
    void submittedAttemptBelowPassMarkExposesFailStatusWithoutRequiringReview() {
        UUID attemptId = UUID.randomUUID();
        ExamAttempt failedByScore = ExamAttempt.builder()
                .id(attemptId)
                .exam(exam)
                .candidate(candidate)
                .score(20)
                .assignedLevel(CompetencyLevel.L5)
                .resultStatus(ResultStatus.SUBMITTED)
                .resultPublishStatus(ResultPublishStatus.PENDING)
                .adminDecision("NONE")
                .startTime(LocalDateTime.now().minusMinutes(10))
                .endTime(LocalDateTime.now())
                .build();

        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(failedByScore));
        when(competencyBandRepository.findByExamId(exam.getId())).thenReturn(AttemptService.getDefaultCompetencyBands());
        when(attemptAnswerRepository.findByAttemptId(attemptId)).thenReturn(List.of());
        when(answerRepository.findByAttemptId(attemptId)).thenReturn(List.of());
        when(sectionRepository.findByExamId(exam.getId())).thenReturn(List.of());
        when(examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attemptId)).thenReturn(List.of());
        when(questionRepository.findByExamId(exam.getId())).thenReturn(List.of());

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) ReflectionTestUtils.invokeMethod(
                adminController, "mapAttemptSummary", failedByScore);

        assertEquals("FAIL", summary.get("result"));
        assertEquals("FAIL", summary.get("autoResult"));
        assertEquals("SUBMITTED", summary.get("rawResultStatus"));
        assertEquals("L5", summary.get("level"));

        ResponseEntity<ApiResponse<Map<String, Object>>> scoreRes = adminController.getAttemptScore(attemptId);
        assertEquals("FAIL", scoreRes.getBody().getData().get("autoResult"));
    }
}
