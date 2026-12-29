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
import com.oryfolks.certify.service.ImprovementAiService.AiAreaFeedback;
import com.oryfolks.certify.service.ImprovementAiService.AiReportEvaluation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class ImprovementInsightsService {

    public static final int REPORT_VERSION = 2;
    private static final String UNCATEGORIZED = "Uncategorized";

    private final ExamAttemptRepository attemptRepository;
    private final UserRepository userRepository;
    private final AttemptAnswerRepository attemptAnswerRepository;
    private final ExamAttemptQuestionRepository examAttemptQuestionRepository;
    private final QuestionRepository questionRepository;
    private final AnswerRepository answerRepository;
    private final AttemptImprovementInsightRepository insightRepository;
    private final ImprovementAiService improvementAiService;
    private final TransactionTemplate transactionTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    // Clean non-alphanumeric for robust topic matching
    private static final Pattern NON_ALPHANUMERIC = Pattern.compile("[^a-zA-Z0-9]");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");

    /**
     * Authoritative entry point for retrieving improvement insights for a published attempt.
     */
    public ImprovementInsightsResponseDTO getInsights(UUID attemptId, String username) {
        // Step 1: Read attempt, verify ownership & publication status inside a short read-only transaction
        AttemptSnapshotContext context = transactionTemplate.execute(status -> {
            ExamAttempt attempt = attemptRepository.findById(attemptId).orElse(null);
            if (attempt == null) {
                return null;
            }

            // Verify candidate ownership
            verifyOwnership(attempt, username);

            // Check publication & decision availability
            if (attempt.getAdminDecision() != null && "REJECTED".equalsIgnoreCase(attempt.getAdminDecision())) {
                return AttemptSnapshotContext.unavailable("REJECTED", attempt.getId());
            }
            if (attempt.getResultStatus() == ResultStatus.TERMINATED) {
                return AttemptSnapshotContext.unavailable("TERMINATED", attempt.getId());
            }
            if (attempt.getResultPublishStatus() != ResultPublishStatus.PUBLISHED) {
                return AttemptSnapshotContext.unavailable("PENDING_APPROVAL", attempt.getId());
            }

            // Load authoritative question set
            List<Question> questions = resolveQuestions(attempt);
            if (questions.isEmpty()) {
                return AttemptSnapshotContext.unavailable("NO_QUESTIONS", attempt.getId());
            }

            // Load saved answers
            Map<UUID, String> savedAnswers = resolveAnswers(attempt, questions);

            Exam exam = attempt.getExam();
            String examTitle = exam != null ? exam.getTitle() : "Certification Exam";
            String stack = exam != null ? exam.getStack() : "General";

            return new AttemptSnapshotContext(attempt, exam, examTitle, stack, questions, savedAnswers);
        });

        if (context == null) {
            throw new BadRequestException("Attempt not found.");
        }
        if (!context.available) {
            return ImprovementInsightsResponseDTO.builder()
                    .attemptId(attemptId)
                    .available(false)
                    .reason(context.unavailableReason)
                    .build();
        }

        // Step 2: Check for a valid persisted snapshot
        Optional<AttemptImprovementInsight> existingInsightOpt = insightRepository.findByAttemptId(attemptId);
        if (existingInsightOpt.isPresent()) {
            AttemptImprovementInsight existing = existingInsightOpt.get();
            boolean isSameVersion = existing.getReportVersion() != null && existing.getReportVersion() == REPORT_VERSION;
            boolean isAiOrFresh = Boolean.TRUE.equals(existing.getAiGenerated()) ||
                    (existing.getGeneratedAt() != null && existing.getGeneratedAt().isAfter(LocalDateTime.now().minusMinutes(15)));

            if (isSameVersion && isAiOrFresh) {
                try {
                    return objectMapper.readValue(existing.getPayload(), ImprovementInsightsResponseDTO.class);
                } catch (Exception e) {
                    log.warn("Failed to deserialize cached improvement insight for attempt {}: {}", attemptId, e.getMessage());
                }
            }
        }

        // Step 3: Run deterministic rule-based analysis
        ImprovementInsightsResponseDTO report = runRuleBasedAnalysis(context);

        // Step 4: AI Coaching Evaluation (run strictly outside database transaction)
        try {
            Optional<AiReportEvaluation> aiEvalOpt = improvementAiService.evaluate(
                    context.examTitle,
                    context.stack,
                    report.getOverallScorePercent(),
                    report.getTopics()
            );

            if (aiEvalOpt.isPresent()) {
                applyAiWithGuardRails(report, aiEvalOpt.get());
            }
        } catch (Exception e) {
            log.warn("AI coaching evaluation failed, using rule-based report: {}", e.getMessage());
        }

        // Step 5: Persist snapshot (catch error so failure to store never breaks response)
        try {
            String payloadJson = objectMapper.writeValueAsString(report);
            AttemptImprovementInsight toSave = existingInsightOpt.orElseGet(() ->
                    AttemptImprovementInsight.builder()
                            .attemptId(attemptId)
                            .build()
            );
            toSave.setPayload(payloadJson);
            toSave.setAiGenerated(report.isAiGenerated());
            toSave.setAiModel(report.getAiModel());
            toSave.setReportVersion(REPORT_VERSION);
            toSave.setGeneratedAt(report.getGeneratedAt());
            insightRepository.save(toSave);
        } catch (Exception e) {
            log.error("Failed to persist improvement insight snapshot for attempt {}: {}", attemptId, e.getMessage());
        }

        return report;
    }

    // ─── Rule-Based Deterministic Analysis ─────────────────────────────

    public ImprovementInsightsResponseDTO runRuleBasedAnalysis(AttemptSnapshotContext ctx) {
        List<Question> questions = ctx.questions;
        Map<UUID, String> answers = ctx.answers;
        Exam exam = ctx.exam;

        Map<String, List<Question>> questionsByTopic = new LinkedHashMap<>();
        int uncategorizedCount = 0;

        for (Question q : questions) {
            String rawTopic = q.getTopic();
            String norm = normalizeTopic(rawTopic);
            if (UNCATEGORIZED.equals(norm)) {
                uncategorizedCount++;
                if (exam != null && exam.getId() != null) {
                    log.warn("Question {} in exam {} has missing/blank topic tag.", q.getId(), exam.getId());
                }
            }
            questionsByTopic.computeIfAbsent(norm, k -> new ArrayList<>()).add(q);
        }

        List<TopicPerformance> topicList = new ArrayList<>();
        double totalWeightedMarksAvailable = 0.0;
        double totalWeightedMarksEarned = 0.0;
        int totalCorrect = 0;

        for (Map.Entry<String, List<Question>> entry : questionsByTopic.entrySet()) {
            String topicName = entry.getKey();
            List<Question> tQuestions = entry.getValue();

            int tTotal = tQuestions.size();
            int tCorrect = 0;
            int tIncorrect = 0;
            int tUnanswered = 0;
            double tMarksEarned = 0.0;
            double tMarksAvailable = 0.0;

            Map<String, int[]> diffCounts = new LinkedHashMap<>();
            diffCounts.put("EASY", new int[]{0, 0});
            diffCounts.put("MEDIUM", new int[]{0, 0});
            diffCounts.put("HARD", new int[]{0, 0});

            for (Question q : tQuestions) {
                String diff = q.getDifficulty() != null ? q.getDifficulty().trim().toUpperCase() : "EASY";
                if (!diffCounts.containsKey(diff)) diff = "EASY";

                double qWeight = exam != null ? exam.getQuestionMarks(diff, questions) : 1.0;
                tMarksAvailable += qWeight;
                totalWeightedMarksAvailable += qWeight;

                diffCounts.get(diff)[0]++; // total in difficulty

                String correctOption = q.getCorrectOption() != null ? q.getCorrectOption().trim() : "";
                String userSelected = answers.get(q.getId());

                if (userSelected == null || userSelected.isBlank()) {
                    tUnanswered++;
                } else if (!correctOption.isEmpty() && correctOption.equalsIgnoreCase(userSelected)) {
                    tCorrect++;
                    tMarksEarned += qWeight;
                    totalWeightedMarksEarned += qWeight;
                    diffCounts.get(diff)[1]++; // correct in difficulty
                } else {
                    tIncorrect++;
                }
            }

            totalCorrect += tCorrect;

            int scorePercent = tMarksAvailable > 0
                    ? (int) Math.round((tMarksEarned / tMarksAvailable) * 100.0)
                    : 0;
            double accuracyPercent = tTotal > 0
                    ? Math.round(((double) tCorrect / tTotal) * 1000.0) / 10.0
                    : 0.0;

            // Evidence tier
            String confidence;
            if (tTotal >= 4) {
                confidence = "SUFFICIENT";
            } else if (tTotal >= 2) {
                confidence = "PRELIMINARY";
            } else {
                confidence = "INSUFFICIENT";
            }

            // Status and priority determination
            int misses = tIncorrect + tUnanswered;
            String status;
            String priority;

            if (misses == 0) {
                status = "STRONG";
                priority = "NONE";
            } else if ("INSUFFICIENT".equals(confidence)) {
                status = "NEEDS_PRACTICE";
                priority = "LOW";
            } else {
                if (scorePercent >= 80) {
                    status = "STRONG";
                    priority = "NONE";
                } else if (scorePercent >= 60) {
                    status = "DEVELOPING";
                    priority = "LOW";
                } else if (scorePercent >= 40) {
                    status = "NEEDS_PRACTICE";
                    priority = "MEDIUM";
                } else {
                    status = "PRIORITY";
                    priority = "HIGH";
                }

                // Evidence cap: PRELIMINARY evidence caps HIGH at MEDIUM
                if ("PRELIMINARY".equals(confidence) && "HIGH".equals(priority)) {
                    priority = "MEDIUM";
                }
            }

            // Messages
            String message;
            if (misses == 0) {
                message = "You answered all " + tTotal + " question" + (tTotal == 1 ? "" : "s") + " correctly in this topic.";
            } else if ("INSUFFICIENT".equals(confidence)) {
                message = "Limited data: you missed the only question in this topic. Try more questions in this topic to assess your understanding.";
            } else if ("PRELIMINARY".equals(confidence)) {
                message = "Early signal: you missed " + misses + " of " + tTotal + " questions. Only " + tTotal + " questions tested this topic, so treat this as a first indication.";
            } else {
                message = "You missed " + misses + " of " + tTotal + " questions in this topic.";
            }

            List<DifficultyBreakdown> difficultyBreakdown = new ArrayList<>();
            for (Map.Entry<String, int[]> dEntry : diffCounts.entrySet()) {
                if (dEntry.getValue()[0] > 0) {
                    difficultyBreakdown.add(DifficultyBreakdown.builder()
                            .level(dEntry.getKey())
                            .total(dEntry.getValue()[0])
                            .correct(dEntry.getValue()[1])
                            .build());
                }
            }

            topicList.add(TopicPerformance.builder()
                    .topic(topicName)
                    .totalQuestions(tTotal)
                    .correct(tCorrect)
                    .incorrect(tIncorrect)
                    .unanswered(tUnanswered)
                    .scorePercent(scorePercent)
                    .accuracyPercent(accuracyPercent)
                    .status(status)
                    .priority(priority)
                    .confidence(confidence)
                    .message(message)
                    .difficulty(difficultyBreakdown)
                    .focusConcepts(new ArrayList<>())
                    .build());
        }

        // Section breakdown
        Map<String, List<Question>> questionsBySection = questions.stream()
                .collect(Collectors.groupingBy(
                        q -> q.getSection() != null && q.getSection().getName() != null && !q.getSection().getName().isBlank()
                                ? q.getSection().getName().trim()
                                : "General",
                        LinkedHashMap::new,
                        Collectors.toList()));

        List<SectionPerformance> sectionList = new ArrayList<>();
        for (Map.Entry<String, List<Question>> sEntry : questionsBySection.entrySet()) {
            String sName = sEntry.getKey();
            List<Question> sQuestions = sEntry.getValue();
            int sTotal = sQuestions.size();
            int sCorrect = 0;
            double sMarksEarned = 0.0;
            double sMarksAvailable = 0.0;

            for (Question q : sQuestions) {
                String diff = q.getDifficulty() != null ? q.getDifficulty().trim().toUpperCase() : "EASY";
                double qWeight = exam != null ? exam.getQuestionMarks(diff, questions) : 1.0;
                sMarksAvailable += qWeight;

                String correctOption = q.getCorrectOption() != null ? q.getCorrectOption().trim() : "";
                String userSelected = answers.get(q.getId());
                if (userSelected != null && !correctOption.isEmpty() && correctOption.equalsIgnoreCase(userSelected)) {
                    sCorrect++;
                    sMarksEarned += qWeight;
                }
            }

            int sScorePercent = sMarksAvailable > 0
                    ? (int) Math.round((sMarksEarned / sMarksAvailable) * 100.0)
                    : 0;

            sectionList.add(SectionPerformance.builder()
                    .name(sName)
                    .totalQuestions(sTotal)
                    .correct(sCorrect)
                    .scorePercent(sScorePercent)
                    .build());
        }

        // Sort topics: Priority (HIGH -> MEDIUM -> LOW -> NONE), marks lost desc, scorePercent asc, name asc
        topicList.sort((a, b) -> {
            int pA = priorityWeight(a.getPriority());
            int pB = priorityWeight(b.getPriority());
            if (pA != pB) return Integer.compare(pA, pB);

            int lostA = a.getTotalQuestions() - a.getCorrect();
            int lostB = b.getTotalQuestions() - b.getCorrect();
            if (lostA != lostB) return Integer.compare(lostB, lostA);

            if (a.getScorePercent() != b.getScorePercent()) {
                return Integer.compare(a.getScorePercent(), b.getScorePercent());
            }
            return a.getTopic().compareToIgnoreCase(b.getTopic());
        });

        int overallScorePercent = totalWeightedMarksAvailable > 0
                ? (int) Math.round((totalWeightedMarksEarned / totalWeightedMarksAvailable) * 100.0)
                : 0;

        // Recommendations (top 5 topics with priority != NONE)
        List<Recommendation> recommendations = buildRuleRecommendations(topicList);

        // Overall summary
        String overallSummary = buildRuleSummary(questions.size(), totalCorrect, overallScorePercent, topicList);

        return ImprovementInsightsResponseDTO.builder()
                .attemptId(ctx.attemptId)
                .available(true)
                .reason(null)
                .examTitle(ctx.examTitle)
                .totalQuestions(questions.size())
                .totalCorrect(totalCorrect)
                .overallScorePercent(overallScorePercent)
                .overallSummary(overallSummary)
                .aiGenerated(false)
                .aiModel(null)
                .generatedAt(LocalDateTime.now())
                .reportVersion(REPORT_VERSION)
                .uncategorizedQuestions(uncategorizedCount)
                .topics(topicList)
                .sections(sectionList)
                .recommendations(recommendations)
                .build();
    }

    // ─── AI Guard-Rails Integration ────────────────────────────────────

    public void applyAiWithGuardRails(ImprovementInsightsResponseDTO report, AiReportEvaluation ai) {
        if (ai == null || ai.getAreas() == null || ai.getAreas().isEmpty()) {
            return;
        }

        Map<String, TopicPerformance> topicMap = new HashMap<>();
        for (TopicPerformance tp : report.getTopics()) {
            topicMap.put(canonicalKey(tp.getTopic()), tp);
        }

        Set<String> processedTopics = new HashSet<>();
        List<TopicPerformance> coachingTopics = new ArrayList<>();

        for (AiAreaFeedback area : ai.getAreas()) {
            if (area.getTopic() == null || area.getTopic().isBlank()) continue;
            String key = canonicalKey(area.getTopic());
            if (!processedTopics.add(key)) continue;

            TopicPerformance tp = topicMap.get(key);
            // Guard-rail: only topics that exist in report AND have priority != NONE
            if (tp == null || "NONE".equalsIgnoreCase(tp.getPriority())) {
                continue;
            }

            // Priority Guard-rail:
            // 1. INSUFFICIENT is ALWAYS LOW
            // 2. PRELIMINARY is AT MOST MEDIUM
            // 3. AI can shift rule priority at most ONE step
            String aiPrio = area.getPriority() != null ? area.getPriority().trim().toUpperCase() : tp.getPriority();
            String rulePrio = tp.getPriority();
            String clampedPrio = clampPriorityShift(rulePrio, aiPrio);

            if ("INSUFFICIENT".equalsIgnoreCase(tp.getConfidence())) {
                clampedPrio = "LOW";
            } else if ("PRELIMINARY".equalsIgnoreCase(tp.getConfidence()) && "HIGH".equalsIgnoreCase(clampedPrio)) {
                clampedPrio = "MEDIUM";
            }
            tp.setPriority(clampedPrio);

            // Sanitize reason (max 300 chars, no control characters)
            if (area.getReason() != null && !area.getReason().isBlank()) {
                String cleanReason = sanitizeText(area.getReason(), 300);
                tp.setAiReason(cleanReason);
            }

            // Sanitize nextStep (max 200 chars)
            if (area.getNextStep() != null && !area.getNextStep().isBlank()) {
                tp.setNextStep(sanitizeText(area.getNextStep(), 200));
            }

            // Sanitize focusConcepts (3-6 concepts, max 60 chars each, case-insensitive deduplication)
            if (area.getFocusConcepts() != null && !area.getFocusConcepts().isEmpty()) {
                Set<String> seen = new HashSet<>();
                List<String> validConcepts = new ArrayList<>();
                for (String c : area.getFocusConcepts()) {
                    if (c == null || c.isBlank()) continue;
                    String sanitizedConcept = sanitizeText(c, 60);
                    if (seen.add(sanitizedConcept.toLowerCase())) {
                        validConcepts.add(sanitizedConcept);
                        if (validConcepts.size() == 6) break;
                    }
                }
                tp.setFocusConcepts(validConcepts);
            }

            coachingTopics.add(tp);
        }

        if (coachingTopics.isEmpty()) {
            return;
        }

        // Re-sort topics: priority first, then AI's recommendation order
        report.getTopics().sort((a, b) -> {
            int pA = priorityWeight(a.getPriority());
            int pB = priorityWeight(b.getPriority());
            if (pA != pB) return Integer.compare(pA, pB);
            int idxA = coachingTopics.indexOf(a);
            int idxB = coachingTopics.indexOf(b);
            if (idxA != -1 && idxB != -1) return Integer.compare(idxA, idxB);
            if (idxA != -1) return -1;
            if (idxB != -1) return 1;
            return a.getTopic().compareToIgnoreCase(b.getTopic());
        });

        // Rebuild recommendations with enriched concepts and steps
        List<Recommendation> newRecs = new ArrayList<>();
        int rank = 1;
        for (TopicPerformance tp : report.getTopics()) {
            if ("NONE".equalsIgnoreCase(tp.getPriority())) continue;
            int misses = tp.getIncorrect() + tp.getUnanswered();
            int practice = "INSUFFICIENT".equalsIgnoreCase(tp.getConfidence()) ? 5 : Math.min(15, Math.max(5, misses * 3));

            String title;
            if ("HIGH".equalsIgnoreCase(tp.getPriority())) {
                title = "Start with " + tp.getTopic();
            } else if ("MEDIUM".equalsIgnoreCase(tp.getPriority())) {
                title = "Look closer at " + tp.getTopic();
            } else {
                title = "Polish " + tp.getTopic();
            }

            String action;
            if (tp.getFocusConcepts() != null && !tp.getFocusConcepts().isEmpty() && "SUFFICIENT".equalsIgnoreCase(tp.getConfidence())) {
                action = "Focus on " + String.join(", ", tp.getFocusConcepts()) + ". Then practise about " + practice + " questions on " + tp.getTopic() + ".";
            } else if (tp.getFocusConcepts() != null && !tp.getFocusConcepts().isEmpty()) {
                action = "This is an early signal from " + tp.getTotalQuestions() + " questions. Review " + String.join(", ", tp.getFocusConcepts()) + ", then attempt about " + practice + " more questions to confirm.";
            } else {
                action = "A focused review of " + tp.getTopic() + " will help close the remaining gaps. Then practise about " + practice + " questions.";
            }

            newRecs.add(Recommendation.builder()
                    .rank(rank++)
                    .topic(tp.getTopic())
                    .priority(tp.getPriority())
                    .title(title)
                    .action(action)
                    .reason(tp.getAiReason() != null ? tp.getAiReason() : tp.getMessage())
                    .focusConcepts(tp.getFocusConcepts() != null ? new ArrayList<>(tp.getFocusConcepts()) : new ArrayList<>())
                    .practiceQuestions(practice)
                    .build());

            if (rank > 5) break;
        }
        report.setRecommendations(newRecs);

        // Update overall summary if valid (max 450 chars)
        if (ai.getOverallSummary() != null && !ai.getOverallSummary().isBlank()) {
            report.setOverallSummary(sanitizeText(ai.getOverallSummary(), 450));
        }

        report.setAiGenerated(true);
        report.setAiModel(ai.getAiModel());
    }

    private String clampPriorityShift(String rulePrio, String aiPrio) {
        int r = priorityWeight(rulePrio); // 0=HIGH, 1=MEDIUM, 2=LOW
        int a = priorityWeight(aiPrio);
        if (a > 2) a = 2; // AI cannot set NONE for an area needing coaching

        if (Math.abs(r - a) <= 1) {
            return priorityFromWeight(a);
        }
        return r < a ? priorityFromWeight(r + 1) : priorityFromWeight(r - 1);
    }

    private int priorityWeight(String p) {
        if (p == null) return 3;
        return switch (p.toUpperCase()) {
            case "HIGH" -> 0;
            case "MEDIUM" -> 1;
            case "LOW" -> 2;
            default -> 3; // NONE
        };
    }

    private String priorityFromWeight(int w) {
        return switch (w) {
            case 0 -> "HIGH";
            case 1 -> "MEDIUM";
            case 2 -> "LOW";
            default -> "NONE";
        };
    }

    private String sanitizeText(String text, int maxLen) {
        if (text == null) return "";
        String clean = text.replaceAll("[\\p{Cntrl}&&[^\r\n\t]]", "").trim();
        clean = MULTI_SPACE.matcher(clean).replaceAll(" ");
        if (clean.length() > maxLen) {
            clean = clean.substring(0, maxLen).trim();
        }
        return clean;
    }

    // ─── Rule-Based Recommendations & Summaries ────────────────────────

    private List<Recommendation> buildRuleRecommendations(List<TopicPerformance> topics) {
        List<Recommendation> list = new ArrayList<>();
        int rank = 1;
        for (TopicPerformance tp : topics) {
            if ("NONE".equalsIgnoreCase(tp.getPriority())) continue;
            int misses = tp.getIncorrect() + tp.getUnanswered();
            int practice = "INSUFFICIENT".equalsIgnoreCase(tp.getConfidence()) ? 5 : Math.min(15, Math.max(5, misses * 3));

            String title;
            if ("HIGH".equalsIgnoreCase(tp.getPriority())) {
                title = "Start with " + tp.getTopic();
            } else if ("MEDIUM".equalsIgnoreCase(tp.getPriority())) {
                title = "Look closer at " + tp.getTopic();
            } else {
                title = "Polish " + tp.getTopic();
            }

            String action = "A short revision of " + tp.getTopic() + " will close the remaining gaps. Then practise about " + practice + " questions.";

            list.add(Recommendation.builder()
                    .rank(rank++)
                    .topic(tp.getTopic())
                    .priority(tp.getPriority())
                    .title(title)
                    .action(action)
                    .reason(tp.getMessage())
                    .focusConcepts(new ArrayList<>())
                    .practiceQuestions(practice)
                    .build());

            if (rank > 5) break;
        }
        return list;
    }

    private String buildRuleSummary(int totalQuestions, int correct, int scorePercent, List<TopicPerformance> topics) {
        List<String> strong = topics.stream()
                .filter(t -> "STRONG".equalsIgnoreCase(t.getStatus()) && !"INSUFFICIENT".equalsIgnoreCase(t.getConfidence()))
                .map(TopicPerformance::getTopic)
                .toList();

        List<String> needsFocus = topics.stream()
                .filter(t -> !"NONE".equalsIgnoreCase(t.getPriority()))
                .map(TopicPerformance::getTopic)
                .toList();

        StringBuilder sb = new StringBuilder();
        sb.append("You answered ").append(correct).append(" of ").append(totalQuestions)
                .append(" questions correctly (").append(scorePercent).append("% weighted score).");

        if (!strong.isEmpty()) {
            sb.append(" Strongest areas: ").append(String.join(", ", strong)).append(".");
        }
        if (!needsFocus.isEmpty()) {
            sb.append(" Focus next on: ").append(String.join(", ", needsFocus)).append(".");
        }
        return sb.toString();
    }

    // ─── Topic Normalization ───────────────────────────────────────────

    public static String normalizeTopic(String topic) {
        if (topic == null || topic.isBlank()) {
            return UNCATEGORIZED;
        }
        String trimmed = MULTI_SPACE.matcher(topic.trim()).replaceAll(" ");
        String key = canonicalKey(trimmed);

        // Alias matching
        if (key.contains("oop") || key.contains("objectoriented") || key.contains("objectorientedprogramming")) {
            return "OOP Concepts";
        }
        if (key.contains("exception") || key.contains("javaexceptions") || key.contains("exceptionhandling")) {
            return "Exception Handling";
        }
        if (key.contains("joins") || key.contains("sqljoins") || key.contains("sqljoin")) {
            return "SQL Joins";
        }
        if (key.contains("multithread") || key.contains("threads") || key.contains("concurrency")) {
            return "Multithreading";
        }
        if (key.contains("collection") || key.contains("javacollections")) {
            return "Collections";
        }

        // Title Case capitalization for display consistency
        return Arrays.stream(trimmed.split("\\s+"))
                .map(w -> w.length() > 1
                        ? Character.toUpperCase(w.charAt(0)) + w.substring(1).toLowerCase()
                        : w.toUpperCase())
                .collect(Collectors.joining(" "));
    }

    public static String canonicalKey(String text) {
        if (text == null) return "";
        return NON_ALPHANUMERIC.matcher(text.toLowerCase()).replaceAll("");
    }

    // ─── Question & Answer Resolution ──────────────────────────────────

    private List<Question> resolveQuestions(ExamAttempt attempt) {
        List<ExamAttemptQuestion> attemptQuestions = examAttemptQuestionRepository
                .findByAttemptIdOrderByQuestionOrderAsc(attempt.getId());
        if (attemptQuestions != null && !attemptQuestions.isEmpty()) {
            return attemptQuestions.stream()
                    .map(ExamAttemptQuestion::getQuestion)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
        }

        Exam exam = attempt.getExam();
        if (exam == null) return List.of();

        List<Question> pool = questionRepository.findByExamIdAndIsActiveTrue(exam.getId());
        if (pool.isEmpty()) {
            pool = questionRepository.findByExamId(exam.getId());
        }
        if (pool.isEmpty() && exam.getStack() != null && !exam.getStack().isBlank()) {
            pool = questionRepository.findByStackIgnoreCaseAndIsActiveTrue(exam.getStack());
            if (pool.isEmpty()) {
                pool = questionRepository.findByStackIgnoreCase(exam.getStack());
            }
        }
        return pool;
    }

    private Map<UUID, String> resolveAnswers(ExamAttempt attempt, List<Question> questions) {
        Map<UUID, String> map = new HashMap<>();

        // 1. AttemptAnswer table (authoritative)
        List<AttemptAnswer> attemptAnswers = attemptAnswerRepository.findByAttemptId(attempt.getId());
        for (AttemptAnswer aa : attemptAnswers) {
            if (aa.getQuestion() != null && aa.getSelectedOption() != null) {
                map.put(aa.getQuestion().getId(), aa.getSelectedOption().trim());
            }
        }

        // 2. Legacy Answer table fallback
        for (Question q : questions) {
            if (!map.containsKey(q.getId())) {
                answerRepository.findByAttemptIdAndQuestionId(attempt.getId(), q.getId())
                        .ifPresent(a -> {
                            if (a.getSelectedOption() != null) {
                                map.put(q.getId(), a.getSelectedOption().trim());
                            }
                        });
            }
        }
        return map;
    }

    private void verifyOwnership(ExamAttempt attempt, String username) {
        if (username == null || username.isBlank() || "admin".equalsIgnoreCase(username)) {
            return; // Admins / internal callers permitted
        }

        User candidate = userRepository.findByUsernameIgnoreCase(username)
                .orElse(null);

        if (attempt.getCandidate() != null && candidate != null && !attempt.getCandidate().getId().equals(candidate.getId())) {
            boolean matchesUsername = attempt.getCandidate().getUsername() != null &&
                    attempt.getCandidate().getUsername().equalsIgnoreCase(candidate.getUsername());
            boolean matchesFullName = attempt.getCandidate().getFullName() != null &&
                    attempt.getCandidate().getFullName().equalsIgnoreCase(candidate.getFullName());
            if (!matchesUsername && !matchesFullName) {
                throw new BadRequestException("You are not authorized to view this attempt.");
            }
        }
    }

    // ─── Helper context holder ─────────────────────────────────────────

    public static class AttemptSnapshotContext {
        public final UUID attemptId;
        public final boolean available;
        public final String unavailableReason;
        public final ExamAttempt attempt;
        public final Exam exam;
        public final String examTitle;
        public final String stack;
        public final List<Question> questions;
        public final Map<UUID, String> answers;

        public AttemptSnapshotContext(
                ExamAttempt attempt,
                Exam exam,
                String examTitle,
                String stack,
                List<Question> questions,
                Map<UUID, String> answers
        ) {
            this.attemptId = attempt.getId();
            this.available = true;
            this.unavailableReason = null;
            this.attempt = attempt;
            this.exam = exam;
            this.examTitle = examTitle;
            this.stack = stack;
            this.questions = questions;
            this.answers = answers;
        }

        private AttemptSnapshotContext(String reason, UUID attemptId) {
            this.attemptId = attemptId;
            this.available = false;
            this.unavailableReason = reason;
            this.attempt = null;
            this.exam = null;
            this.examTitle = null;
            this.stack = null;
            this.questions = List.of();
            this.answers = Map.of();
        }

        public static AttemptSnapshotContext unavailable(String reason, UUID attemptId) {
            return new AttemptSnapshotContext(reason, attemptId);
        }
    }
}
