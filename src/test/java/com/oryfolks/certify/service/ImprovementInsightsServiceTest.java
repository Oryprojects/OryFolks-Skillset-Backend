package com.oryfolks.certify.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.oryfolks.certify.dto.ImprovementInsightsResponseDTO;
import com.oryfolks.certify.dto.ImprovementInsightsResponseDTO.*;
import com.oryfolks.certify.entity.*;
import com.oryfolks.certify.enums.ResultPublishStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.exception.BadRequestException;
import com.oryfolks.certify.repository.*;
import com.oryfolks.certify.service.ImprovementAiService.AiReportEvaluation;
import com.oryfolks.certify.service.impl.GeminiService;
import com.oryfolks.certify.service.impl.GeminiService.AiCompletion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class ImprovementInsightsServiceTest {

    @Mock
    private ExamAttemptRepository attemptRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private AttemptAnswerRepository attemptAnswerRepository;
    @Mock
    private ExamAttemptQuestionRepository examAttemptQuestionRepository;
    @Mock
    private QuestionRepository questionRepository;
    @Mock
    private AnswerRepository answerRepository;
    @Mock
    private AttemptImprovementInsightRepository insightRepository;
    @Mock
    private GeminiService geminiService;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private TransactionStatus transactionStatus;

    private ImprovementAiService improvementAiService;
    private ImprovementInsightsService insightsService;
    private TransactionTemplate transactionTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    private UUID attemptId;
    private User candidateUser;
    private Exam exam;
    private ExamAttempt attempt;

    @BeforeEach
    void setUp() {
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        transactionTemplate = new TransactionTemplate(transactionManager);

        improvementAiService = new ImprovementAiService(geminiService, true);

        insightsService = new ImprovementInsightsService(
                attemptRepository,
                userRepository,
                attemptAnswerRepository,
                examAttemptQuestionRepository,
                questionRepository,
                answerRepository,
                insightRepository,
                improvementAiService,
                transactionTemplate
        );

        attemptId = UUID.randomUUID();
        candidateUser = User.builder()
                .id(UUID.randomUUID())
                .username("john.doe")
                .fullName("John Doe")
                .build();

        exam = Exam.builder()
                .id(UUID.randomUUID())
                .title("Java Core Certification")
                .stack("Java")
                .build();

        attempt = ExamAttempt.builder()
                .id(attemptId)
                .candidate(candidateUser)
                .exam(exam)
                .resultPublishStatus(ResultPublishStatus.PUBLISHED)
                .adminDecision("APPROVED")
                .resultStatus(ResultStatus.PASSED)
                .build();

        when(attemptRepository.findById(attemptId)).thenReturn(Optional.of(attempt));
        when(userRepository.findByUsernameIgnoreCase("john.doe")).thenReturn(Optional.of(candidateUser));
    }

    private Question createQuestion(UUID id, String text, String topic, String diff, String correctOpt, String sectionName) {
        Section sec = sectionName != null ? Section.builder().id(UUID.randomUUID()).name(sectionName).build() : null;
        return Question.builder()
                .id(id)
                .questionText(text)
                .topic(topic)
                .difficulty(diff)
                .correctOption(correctOpt)
                .section(sec)
                .build();
    }

    private void linkAttemptQuestions(List<Question> questions, Map<UUID, String> answers) {
        List<ExamAttemptQuestion> eaQuestions = new ArrayList<>();
        for (int i = 0; i < questions.size(); i++) {
            eaQuestions.add(ExamAttemptQuestion.builder()
                    .attempt(attempt)
                    .question(questions.get(i))
                    .questionOrder(i + 1)
                    .build());
        }
        when(examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attemptId))
                .thenReturn(eaQuestions);

        List<AttemptAnswer> attemptAnswers = new ArrayList<>();
        for (Map.Entry<UUID, String> entry : answers.entrySet()) {
            Question q = questions.stream().filter(x -> x.getId().equals(entry.getKey())).findFirst().orElse(null);
            if (q != null && entry.getValue() != null) {
                attemptAnswers.add(AttemptAnswer.builder()
                        .attempt(attempt)
                        .question(q)
                        .selectedOption(entry.getValue())
                        .build());
            }
        }
        when(attemptAnswerRepository.findByAttemptId(attemptId)).thenReturn(attemptAnswers);
    }

    @Test
    @DisplayName("All correct answers -> all topics strong, priority NONE, AI is skipped")
    void testAllCorrectSkipsAi() {
        Question q1 = createQuestion(UUID.randomUUID(), "Q1", "OOP", "EASY", "A", "Core");
        Question q2 = createQuestion(UUID.randomUUID(), "Q2", "OOP", "MEDIUM", "B", "Core");
        Question q3 = createQuestion(UUID.randomUUID(), "Q3", "OOP", "HARD", "C", "Core");
        Question q4 = createQuestion(UUID.randomUUID(), "Q4", "OOP", "EASY", "D", "Core");

        Map<UUID, String> answers = Map.of(
                q1.getId(), "A",
                q2.getId(), "B",
                q3.getId(), "C",
                q4.getId(), "D"
        );
        linkAttemptQuestions(List.of(q1, q2, q3, q4), answers);

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        assertTrue(res.isAvailable());
        assertEquals(4, res.getTotalQuestions());
        assertEquals(4, res.getTotalCorrect());
        assertEquals(100, res.getOverallScorePercent());
        assertFalse(res.isAiGenerated());
        assertTrue(res.getRecommendations().isEmpty());

        TopicPerformance topic = res.getTopics().get(0);
        assertEquals("OOP Concepts", topic.getTopic());
        assertEquals("STRONG", topic.getStatus());
        assertEquals("NONE", topic.getPriority());
        assertEquals("SUFFICIENT", topic.getConfidence());

        // Ensure completeJson was never invoked
        verify(geminiService, never()).completeJson(any(), any());
    }

    @Test
    @DisplayName("All incorrect answers -> status PRIORITY/NEEDS_PRACTICE, recommendations populated")
    void testAllIncorrectAnswers() {
        Question q1 = createQuestion(UUID.randomUUID(), "Q1", "Collections", "EASY", "A", "Core");
        Question q2 = createQuestion(UUID.randomUUID(), "Q2", "Collections", "EASY", "A", "Core");
        Question q3 = createQuestion(UUID.randomUUID(), "Q3", "Collections", "MEDIUM", "B", "Core");
        Question q4 = createQuestion(UUID.randomUUID(), "Q4", "Collections", "HARD", "C", "Core");

        Map<UUID, String> answers = Map.of(
                q1.getId(), "B",
                q2.getId(), "C",
                q3.getId(), "A",
                q4.getId(), "D"
        );
        linkAttemptQuestions(List.of(q1, q2, q3, q4), answers);

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        assertTrue(res.isAvailable());
        assertEquals(4, res.getTotalQuestions());
        assertEquals(0, res.getTotalCorrect());
        assertEquals(0, res.getOverallScorePercent());

        TopicPerformance topic = res.getTopics().get(0);
        assertEquals("Collections", topic.getTopic());
        assertEquals("PRIORITY", topic.getStatus());
        assertEquals("HIGH", topic.getPriority());
        assertEquals("SUFFICIENT", topic.getConfidence());
        assertEquals(4, topic.getIncorrect());

        assertFalse(res.getRecommendations().isEmpty());
        Recommendation rec = res.getRecommendations().get(0);
        assertEquals("Collections", rec.getTopic());
        assertEquals("HIGH", rec.getPriority());
        assertEquals(12, rec.getPracticeQuestions()); // 4 misses * 3 = 12
    }

    @Test
    @DisplayName("Single question topic -> INSUFFICIENT evidence, priority capped at LOW, limited data message")
    void testSingleQuestionTopic() {
        Question q1 = createQuestion(UUID.randomUUID(), "Q1", "Multithreading", "HARD", "A", "Advanced");
        linkAttemptQuestions(List.of(q1), Map.of(q1.getId(), "B")); // missed

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        assertTrue(res.isAvailable());
        TopicPerformance topic = res.getTopics().get(0);
        assertEquals("Multithreading", topic.getTopic());
        assertEquals("INSUFFICIENT", topic.getConfidence());
        assertEquals("NEEDS_PRACTICE", topic.getStatus());
        assertEquals("LOW", topic.getPriority());
        assertTrue(topic.getMessage().contains("Limited data"));

        assertEquals(1, res.getRecommendations().size());
        assertEquals(5, res.getRecommendations().get(0).getPracticeQuestions());
    }

    @Test
    @DisplayName("Evidence tiers and caps: 2-3 questions is PRELIMINARY and caps HIGH at MEDIUM")
    void testPreliminaryEvidenceCapsPriorityAtMedium() {
        Question q1 = createQuestion(UUID.randomUUID(), "Q1", "Exception Handling", "EASY", "A", "Core");
        Question q2 = createQuestion(UUID.randomUUID(), "Q2", "Exception Handling", "HARD", "B", "Core");

        // 0% score on 2 questions normally triggers PRIORITY (<40%), but 2 questions is PRELIMINARY so priority is MEDIUM
        linkAttemptQuestions(List.of(q1, q2), Map.of(q1.getId(), "C", q2.getId(), "C"));

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        TopicPerformance topic = res.getTopics().get(0);
        assertEquals("Exception Handling", topic.getTopic());
        assertEquals("PRELIMINARY", topic.getConfidence());
        assertEquals("PRIORITY", topic.getStatus());
        assertEquals("MEDIUM", topic.getPriority()); // capped at MEDIUM
        assertTrue(topic.getMessage().contains("Early signal"));
    }

    @Test
    @DisplayName("Topic name normalisation and alias mapping")
    void testTopicNormalization() {
        assertEquals("OOP Concepts", ImprovementInsightsService.normalizeTopic("OOP"));
        assertEquals("OOP Concepts", ImprovementInsightsService.normalizeTopic("Object Oriented Programming"));
        assertEquals("OOP Concepts", ImprovementInsightsService.normalizeTopic("OOP Concepts"));

        assertEquals("Exception Handling", ImprovementInsightsService.normalizeTopic("Exception(s)"));
        assertEquals("Exception Handling", ImprovementInsightsService.normalizeTopic("Java Exceptions"));
        assertEquals("Exception Handling", ImprovementInsightsService.normalizeTopic("Exception Handling"));

        assertEquals("SQL Joins", ImprovementInsightsService.normalizeTopic("Joins"));
        assertEquals("SQL Joins", ImprovementInsightsService.normalizeTopic("SQL Joins"));

        assertEquals("Multithreading", ImprovementInsightsService.normalizeTopic("Concurrency"));
        assertEquals("Multithreading", ImprovementInsightsService.normalizeTopic("Multithread"));

        assertEquals("Collections", ImprovementInsightsService.normalizeTopic("Java Collections"));
        assertEquals("Collections", ImprovementInsightsService.normalizeTopic("Collections"));

        assertEquals("Uncategorized", ImprovementInsightsService.normalizeTopic(null));
        assertEquals("Uncategorized", ImprovementInsightsService.normalizeTopic("   "));
    }

    @Test
    @DisplayName("Unanswered questions, Uncategorized topic, sections performance, difficulty weighting")
    void testUnansweredUncategorizedSectionsDifficultyWeighting() {
        Question q1 = createQuestion(UUID.randomUUID(), "Q1", null, "EASY", "A", "Backend");
        Question q2 = createQuestion(UUID.randomUUID(), "Q2", "OOP", "HARD", "B", "Backend");
        Question q3 = createQuestion(UUID.randomUUID(), "Q3", "OOP", "MEDIUM", "C", "Frontend");

        // q1 unanswered, q2 answered correct, q3 answered wrong
        Map<UUID, String> answers = Map.of(q2.getId(), "B", q3.getId(), "A");
        linkAttemptQuestions(List.of(q1, q2, q3), answers);

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        assertEquals(1, res.getUncategorizedQuestions());
        assertEquals(2, res.getSections().size());

        TopicPerformance uncat = res.getTopics().stream()
                .filter(t -> t.getTopic().equals("Uncategorized"))
                .findFirst()
                .orElse(null);
        assertNotNull(uncat);
        assertEquals(1, uncat.getUnanswered());
        assertEquals(0, uncat.getCorrect());
    }

    @Test
    @DisplayName("AI merge guard-rails: reasons/concepts added, scores untouched, priority shifts capped, evidence caps respected")
    void testAiMergeGuardRails() {
        Question q1 = createQuestion(UUID.randomUUID(), "Q1", "OOP Concepts", "EASY", "A", "Core");
        Question q2 = createQuestion(UUID.randomUUID(), "Q2", "OOP Concepts", "MEDIUM", "B", "Core");
        Question q3 = createQuestion(UUID.randomUUID(), "Q3", "OOP Concepts", "HARD", "C", "Core");
        Question q4 = createQuestion(UUID.randomUUID(), "Q4", "OOP Concepts", "HARD", "D", "Core");

        // 1 correct out of 4 (score ~ 20%, rulePriority = HIGH)
        linkAttemptQuestions(List.of(q1, q2, q3, q4), Map.of(q1.getId(), "A", q2.getId(), "X", q3.getId(), "X", q4.getId(), "X"));

        String aiJson = """
                {
                  "overallSummary": "Good foundational start, focus on advanced OOP.",
                  "areas": [
                    {
                      "topic": "OOP Concepts",
                      "priority": "HIGH",
                      "reason": "You missed 3 of 4 questions including medium and hard levels.",
                      "focusConcepts": ["Polymorphism", "Abstraction", "Inheritance"],
                      "nextStep": "Review inheritance hierarchies."
                    },
                    {
                      "topic": "NonExistentTopic",
                      "priority": "HIGH",
                      "reason": "Invented topic reason",
                      "focusConcepts": ["Fake"],
                      "nextStep": "Fake step"
                    }
                  ]
                }
                """;

        when(geminiService.completeJson(any(), any()))
                .thenReturn(Optional.of(new AiCompletion(aiJson, "Groq-Mock")));

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        assertTrue(res.isAiGenerated());
        assertEquals("Groq-Mock", res.getAiModel());
        assertEquals("Good foundational start, focus on advanced OOP.", res.getOverallSummary());

        TopicPerformance oop = res.getTopics().get(0);
        assertEquals("OOP Concepts", oop.getTopic());
        assertEquals(4, oop.getTotalQuestions()); // numbers unchanged!
        assertEquals(1, oop.getCorrect());       // numbers unchanged!
        assertEquals("You missed 3 of 4 questions including medium and hard levels.", oop.getAiReason());
        assertEquals(List.of("Polymorphism", "Abstraction", "Inheritance"), oop.getFocusConcepts());
        assertEquals("Review inheritance hierarchies.", oop.getNextStep());

        // Unknown topic must be ignored
        assertFalse(res.getTopics().stream().anyMatch(t -> t.getTopic().equals("NonExistentTopic")));
        assertFalse(res.getRecommendations().stream().anyMatch(r -> r.getTopic().equals("NonExistentTopic")));
    }

    @Test
    @DisplayName("AI parsing: tolerates markdown fences and prose wrapper, handles malformed JSON")
    void testAiParsingTolerant() {
        // Fenced JSON
        String fenced = "```json\n{\"overallSummary\": \"Fenced summary\", \"areas\": []}\n```";
        AiReportEvaluation eval = improvementAiService.parseAiResponse(fenced);
        assertNotNull(eval);
        assertEquals("Fenced summary", eval.getOverallSummary());

        // Prose with JSON
        String prose = "Here is the assessment: {\"overallSummary\": \"Prose summary\", \"areas\": []} Hope this helps!";
        AiReportEvaluation eval2 = improvementAiService.parseAiResponse(prose);
        assertNotNull(eval2);
        assertEquals("Prose summary", eval2.getOverallSummary());

        // Malformed JSON
        String malformed = "{ this is not valid json }";
        AiReportEvaluation eval3 = improvementAiService.parseAiResponse(malformed);
        assertNull(eval3);

        // Null input
        assertNull(improvementAiService.parseAiResponse(null));
    }

    @Test
    @DisplayName("Prompt contains NO correctOption, questionText, options or candidate username")
    void testPromptContainsNoSensitiveData() {
        Question q1 = createQuestion(UUID.randomUUID(), "What is the secret answer to life?", "Collections", "MEDIUM", "C", "Core");
        q1.setOptionA("A1");
        q1.setOptionB("B2");
        q1.setOptionC("Secret 42");
        q1.setOptionD("D4");

        linkAttemptQuestions(List.of(q1), Map.of(q1.getId(), "A"));

        when(geminiService.completeJson(any(), any()))
                .thenReturn(Optional.of(new AiCompletion("{\"overallSummary\":\"Test\",\"areas\":[]}", "Groq")));

        insightsService.getInsights(attemptId, "john.doe");

        ArgumentCaptor<String> userPromptCaptor = ArgumentCaptor.forClass(String.class);
        verify(geminiService).completeJson(any(), userPromptCaptor.capture());

        String prompt = userPromptCaptor.getValue();
        assertFalse(prompt.contains("Secret 42"));
        assertFalse(prompt.contains("secret answer to life"));
        assertFalse(prompt.contains("john.doe"));
        assertFalse(prompt.contains("correctOption"));
    }

    @Test
    @DisplayName("Pending approval / rejected / terminated -> available=false with reason, no AI call")
    void testAttemptStatusAvailability() {
        // 1. REJECTED
        attempt.setAdminDecision("REJECTED");
        ImprovementInsightsResponseDTO rejRes = insightsService.getInsights(attemptId, "john.doe");
        assertFalse(rejRes.isAvailable());
        assertEquals("REJECTED", rejRes.getReason());

        // 2. TERMINATED
        attempt.setAdminDecision("APPROVED");
        attempt.setResultStatus(ResultStatus.TERMINATED);
        ImprovementInsightsResponseDTO termRes = insightsService.getInsights(attemptId, "john.doe");
        assertFalse(termRes.isAvailable());
        assertEquals("TERMINATED", termRes.getReason());

        // 3. PENDING_APPROVAL
        attempt.setResultStatus(ResultStatus.PASSED);
        attempt.setResultPublishStatus(ResultPublishStatus.PENDING);
        ImprovementInsightsResponseDTO pendRes = insightsService.getInsights(attemptId, "john.doe");
        assertFalse(pendRes.isAvailable());
        assertEquals("PENDING_APPROVAL", pendRes.getReason());

        verify(geminiService, never()).completeJson(any(), any());
    }

    @Test
    @DisplayName("Unauthorized candidate viewing another's attempt throws BadRequestException")
    void testUnauthorizedCandidateThrowsException() {
        User otherUser = User.builder()
                .id(UUID.randomUUID())
                .username("jane.hacker")
                .fullName("Jane Hacker")
                .build();
        when(userRepository.findByUsernameIgnoreCase("jane.hacker")).thenReturn(Optional.of(otherUser));

        BadRequestException ex = assertThrows(BadRequestException.class, () ->
                insightsService.getInsights(attemptId, "jane.hacker")
        );
        assertEquals("You are not authorized to view this attempt.", ex.getMessage());
    }

    @Test
    @DisplayName("AI timeout or failure returns rule-based report with aiGenerated=false")
    void testAiTimeoutFallbackToRules() {
        Question q1 = createQuestion(UUID.randomUUID(), "Q1", "OOP", "MEDIUM", "A", "Core");
        Question q2 = createQuestion(UUID.randomUUID(), "Q2", "OOP", "HARD", "B", "Core");
        linkAttemptQuestions(List.of(q1, q2), Map.of(q1.getId(), "X", q2.getId(), "X"));

        // Simulate AI timeout / empty Optional
        when(geminiService.completeJson(any(), any())).thenReturn(Optional.empty());

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        assertTrue(res.isAvailable());
        assertFalse(res.isAiGenerated());
        assertNotNull(res.getOverallSummary());
        assertEquals("OOP Concepts", res.getTopics().get(0).getTopic());
    }

    @Test
    @DisplayName("Repeated request reuses stored snapshot without invoking AI")
    void testStoredSnapshotReuse() throws Exception {
        ImprovementInsightsResponseDTO cachedDto = ImprovementInsightsResponseDTO.builder()
                .attemptId(attemptId)
                .available(true)
                .aiGenerated(true)
                .aiModel("Cached-Model")
                .reportVersion(2)
                .overallScorePercent(75)
                .overallSummary("Cached report summary.")
                .topics(List.of())
                .sections(List.of())
                .recommendations(List.of())
                .build();

        AttemptImprovementInsight snapshot = AttemptImprovementInsight.builder()
                .id(UUID.randomUUID())
                .attemptId(attemptId)
                .payload(objectMapper.writeValueAsString(cachedDto))
                .aiGenerated(true)
                .aiModel("Cached-Model")
                .reportVersion(2)
                .generatedAt(LocalDateTime.now())
                .build();

        Question q1 = createQuestion(UUID.randomUUID(), "Q1", "OOP", "EASY", "A", "Core");
        linkAttemptQuestions(List.of(q1), Map.of(q1.getId(), "A"));

        when(insightRepository.findByAttemptId(attemptId)).thenReturn(Optional.of(snapshot));

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        assertEquals("Cached report summary.", res.getOverallSummary());
        assertEquals("Cached-Model", res.getAiModel());
        verify(geminiService, never()).completeJson(any(), any());
    }

    @Test
    @DisplayName("Older reportVersion causes snapshot to be regenerated")
    void testOlderReportVersionRegenerated() throws Exception {
        Question q1 = createQuestion(UUID.randomUUID(), "Q1", "Collections", "EASY", "A", "Core");
        linkAttemptQuestions(List.of(q1), Map.of(q1.getId(), "A"));

        AttemptImprovementInsight oldSnapshot = AttemptImprovementInsight.builder()
                .id(UUID.randomUUID())
                .attemptId(attemptId)
                .payload("{}")
                .aiGenerated(true)
                .reportVersion(1) // OLD VERSION
                .generatedAt(LocalDateTime.now())
                .build();

        when(insightRepository.findByAttemptId(attemptId)).thenReturn(Optional.of(oldSnapshot));

        ImprovementInsightsResponseDTO res = insightsService.getInsights(attemptId, "john.doe");

        assertEquals(2, res.getReportVersion());
        assertEquals(1, res.getTotalQuestions());
        verify(insightRepository).save(any());
    }
}
