package com.oryfolks.certify.util;

import com.oryfolks.certify.entity.ApprovalRequest;
import com.oryfolks.certify.entity.ExamAttempt;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.service.AttemptService;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Shared evaluator for standard exam retry locks and time-limited admin override windows.
 */
public final class RetryLockEvaluator {

    private RetryLockEvaluator() {
    }

    public record LockEvaluation(
            boolean withinStandardLock,
            boolean overrideActive,
            boolean locked,
            boolean canAttempt,
            int retryDaysLeft,
            LocalDateTime nextEligibleDate
    ) {
    }

    public static LocalDateTime resolveAttemptTimestamp(ExamAttempt attempt) {
        if (attempt == null) {
            return null;
        }
        return attempt.getEndTime() != null ? attempt.getEndTime() : attempt.getCreatedAt();
    }

    public static LocalDateTime resolveApprovalTimestamp(ApprovalRequest req) {
        if (req == null) {
            return null;
        }
        if (req.getResolvedAt() != null) {
            return req.getResolvedAt();
        }
        if (req.getRequestedAt() != null) {
            return req.getRequestedAt();
        }
        return req.getCreatedAt();
    }

    public static ApprovalRequest pickLatestApproval(ApprovalRequest first, ApprovalRequest second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        LocalDateTime t1 = resolveApprovalTimestamp(first);
        LocalDateTime t2 = resolveApprovalTimestamp(second);
        if (t1 == null) {
            return second;
        }
        if (t2 == null) {
            return first;
        }
        return t2.isAfter(t1) ? second : first;
    }

    public static LockEvaluation evaluate(
            ExamAttempt attempt,
            List<ExamAttempt> candidateAttempts,
            ApprovalRequest latestApproval,
            int retryLockDurationDays,
            int overrideLockDurationDays,
            LocalDateTime now) {

        if (attempt == null) {
            return new LockEvaluation(false, false, false, true, 0, null);
        }

        LocalDateTime currentTime = now != null ? now : LocalDateTime.now();
        List<ExamAttempt> attempts = candidateAttempts != null ? candidateAttempts : List.of();

        ExamAttempt evalAttempt = attempt;
        if (attempt.getResultStatus() == ResultStatus.IN_PROGRESS && attempt.getExam() != null) {
            Optional<ExamAttempt> completedOpt = attempts.stream()
                    .filter(a -> a != null
                            && a.getResultStatus() != ResultStatus.IN_PROGRESS
                            && AttemptService.isSameExam(a.getExam(), attempt.getExam()))
                    .max(java.util.Comparator.comparing(
                            RetryLockEvaluator::resolveAttemptTimestamp,
                            java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
            if (completedOpt.isPresent()) {
                evalAttempt = completedOpt.get();
            }
        }

        if (evalAttempt.getResultStatus() == ResultStatus.IN_PROGRESS) {
            return new LockEvaluation(false, false, false, true, 0, null);
        }

        LocalDateTime refTime = resolveAttemptTimestamp(evalAttempt);

        int lockDays = retryLockDurationDays > 0 ? retryLockDurationDays : 3;
        int overrideDays = overrideLockDurationDays > 0 ? overrideLockDurationDays : 1;

        boolean newerCompletedExists = false;
        LocalDateTime baseTimestamp = attempt.getResultStatus() == ResultStatus.IN_PROGRESS
                ? refTime
                : resolveAttemptTimestamp(attempt);
        if (baseTimestamp != null && attempt.getExam() != null) {
            final ExamAttempt referenceAttempt = evalAttempt;
            newerCompletedExists = attempts.stream()
                    .anyMatch(a -> a != null
                            && a != referenceAttempt
                            && (referenceAttempt.getId() == null || !referenceAttempt.getId().equals(a.getId()))
                            && a.getResultStatus() != ResultStatus.IN_PROGRESS
                            && AttemptService.isSameExam(a.getExam(), attempt.getExam())
                            && resolveAttemptTimestamp(a) != null
                            && resolveAttemptTimestamp(a).isAfter(baseTimestamp));
        }

        LocalDateTime overrideExpiresAt = null;
        if (!newerCompletedExists) {
            if (latestApproval != null && "APPROVED".equalsIgnoreCase(latestApproval.getStatus())) {
                LocalDateTime approvedAt = resolveApprovalTimestamp(latestApproval);
                if (approvedAt != null && refTime != null && !refTime.isAfter(approvedAt)) {
                    overrideExpiresAt = approvedAt.plusDays(overrideDays);
                }
            } else if (latestApproval == null && Boolean.TRUE.equals(evalAttempt.getRetryOverrideApproved())) {
                // Fallback for legacy rows that have retryOverrideApproved=true without an ApprovalRequest record
                if (refTime != null) {
                    overrideExpiresAt = refTime.plusDays(overrideDays);
                }
            }
        }

        boolean overrideActive = overrideExpiresAt != null && !currentTime.isAfter(overrideExpiresAt);
        LocalDateTime lockStart = overrideExpiresAt != null ? overrideExpiresAt : refTime;
        LocalDateTime nextEligibleDate = lockStart != null ? lockStart.plusDays(lockDays) : null;
        boolean withinStandardLock = nextEligibleDate != null && currentTime.isBefore(nextEligibleDate);

        boolean locked = withinStandardLock && !overrideActive;
        boolean canAttempt = !locked;
        int retryDaysLeft = 0;
        if (locked && nextEligibleDate != null) {
            long remainingSeconds = Math.max(1L, Duration.between(currentTime, nextEligibleDate).getSeconds());
            retryDaysLeft = (int) Math.max(1L, (remainingSeconds + 86399L) / 86400L);
        }

        return new LockEvaluation(withinStandardLock, overrideActive, locked, canAttempt, retryDaysLeft, nextEligibleDate);
    }
}
