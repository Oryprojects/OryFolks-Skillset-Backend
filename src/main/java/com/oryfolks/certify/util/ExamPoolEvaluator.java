package com.oryfolks.certify.util;

import com.oryfolks.certify.entity.Exam;
import com.oryfolks.certify.entity.Question;

import java.util.ArrayList;
import java.util.List;

/**
 * Shared evaluator for exam question pool size and per-difficulty active question requirements.
 */
public final class ExamPoolEvaluator {

    private ExamPoolEvaluator() {
    }

    public record PoolEligibility(
            boolean eligible,
            int poolSize,
            int perAttempt,
            long activeTotal,
            long remainingQuestionsNeeded,
            int reqBeginner,
            int reqIntermediate,
            int reqAdvanced,
            long activeBeginner,
            long activeIntermediate,
            long activeAdvanced,
            String ineligibilityReason
    ) {
    }

    public static boolean isQuestionActive(Question q) {
        if (q == null) {
            return false;
        }
        if (Boolean.FALSE.equals(q.getIsActive())) {
            return false;
        }
        if ("INACTIVE".equalsIgnoreCase(q.getStatus())) {
            return false;
        }
        return Boolean.TRUE.equals(q.getIsActive()) || "ACTIVE".equalsIgnoreCase(q.getStatus());
    }

    public static PoolEligibility evaluate(Exam exam, List<Question> examQuestions) {
        if (exam == null) {
            return new PoolEligibility(false, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, "Exam not found.");
        }

        int poolSize = exam.getQuestionPool() != null
                ? exam.getQuestionPool()
                : (exam.getQuestionPoolSize() != null ? exam.getQuestionPoolSize() : 0);

        Integer perAttemptRaw = exam.getPerAttempt() != null
                ? exam.getPerAttempt()
                : exam.getQuestionsPerAttempt();
        int perAttempt = perAttemptRaw != null ? perAttemptRaw : 0;

        long activeBeginner = 0;
        long activeIntermediate = 0;
        long activeAdvanced = 0;

        if (examQuestions != null) {
            for (Question q : examQuestions) {
                if (!isQuestionActive(q)) {
                    continue;
                }
                String diff = q.getDifficulty() != null ? q.getDifficulty().trim().toUpperCase() : "EASY";
                if ("HARD".equals(diff)) {
                    activeAdvanced++;
                } else if ("MEDIUM".equals(diff)) {
                    activeIntermediate++;
                } else {
                    activeBeginner++;
                }
            }
        }

        long activeTotal = activeBeginner + activeIntermediate + activeAdvanced;
        int minTotalRequired = Math.max(poolSize, perAttempt);
        long remainingNeeded = Math.max(0L, minTotalRequired - activeTotal);

        int requiredForDifficulty = perAttempt > 0 ? perAttempt : poolSize;
        int reqBeginner = 0;
        int reqIntermediate = 0;
        int reqAdvanced = 0;

        if (requiredForDifficulty > 0) {
            String diffMode = exam.getDifficultyMode() != null
                    ? exam.getDifficultyMode().trim().toUpperCase()
                    : "NONE";
            if ("EASY".equalsIgnoreCase(diffMode)) {
                reqBeginner = requiredForDifficulty;
            } else if ("MEDIUM".equalsIgnoreCase(diffMode)) {
                reqIntermediate = requiredForDifficulty;
            } else if ("HARD".equalsIgnoreCase(diffMode)) {
                reqAdvanced = requiredForDifficulty;
            } else if ("MANUAL".equalsIgnoreCase(diffMode)) {
                int bPct = exam.getBeginnerPct() != null ? exam.getBeginnerPct() : 40;
                int iPct = exam.getIntermediatePct() != null ? exam.getIntermediatePct() : 40;
                int aPct = exam.getAdvancedPct() != null ? exam.getAdvancedPct() : 20;
                DifficultyCalculator.DifficultyCounts counts = DifficultyCalculator.calculateCounts(
                        requiredForDifficulty, bPct, iPct, aPct);
                reqBeginner = counts.getBeginner();
                reqIntermediate = counts.getIntermediate();
                reqAdvanced = counts.getAdvanced();
            } else {
                // Default / Auto-distribute: 50% Easy, 30% Medium, 20% Hard
                reqBeginner = (int) Math.round(requiredForDifficulty * 0.50);
                reqIntermediate = (int) Math.round(requiredForDifficulty * 0.30);
                reqAdvanced = requiredForDifficulty - reqBeginner - reqIntermediate;
            }
        }

        List<String> failures = new ArrayList<>();
        if (poolSize <= 0 || activeTotal < minTotalRequired) {
            failures.add(String.format(
                    "Required Question Pool Size is %d, but currently only %d active question(s) are available (%d more needed)",
                    minTotalRequired, activeTotal, remainingNeeded));
        }
        if (activeBeginner < reqBeginner) {
            failures.add(String.format(
                    "Beginner requires %d active question(s), but only %d are available (%d more needed)",
                    reqBeginner, activeBeginner, reqBeginner - activeBeginner));
        }
        if (activeIntermediate < reqIntermediate) {
            failures.add(String.format(
                    "Intermediate requires %d active question(s), but only %d are available (%d more needed)",
                    reqIntermediate, activeIntermediate, reqIntermediate - activeIntermediate));
        }
        if (activeAdvanced < reqAdvanced) {
            failures.add(String.format(
                    "Advanced requires %d active question(s), but only %d are available (%d more needed)",
                    reqAdvanced, activeAdvanced, reqAdvanced - activeAdvanced));
        }

        boolean eligible = failures.isEmpty();
        String reason = eligible ? null : "Cannot activate exam. " + String.join("; ", failures) + ".";

        return new PoolEligibility(
                eligible,
                poolSize,
                perAttempt,
                activeTotal,
                remainingNeeded,
                reqBeginner,
                reqIntermediate,
                reqAdvanced,
                activeBeginner,
                activeIntermediate,
                activeAdvanced,
                reason
        );
    }
}

