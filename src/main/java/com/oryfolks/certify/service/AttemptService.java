package com.oryfolks.certify.service;

import com.oryfolks.certify.dto.AnswerSubmission;
import com.oryfolks.certify.dto.StartExamRequestDTO;
import com.oryfolks.certify.dto.StartExamResponseDTO;
import com.oryfolks.certify.dto.SubmitExamRequestDTO;
import com.oryfolks.certify.dto.SubmitExamResponseDTO;
import com.oryfolks.certify.entity.*;
import com.oryfolks.certify.enums.CompetencyLevel;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.enums.ResultPublishStatus;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.exception.BadRequestException;
import com.oryfolks.certify.exception.ResourceNotFoundException;
import com.oryfolks.certify.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.*;

@Service
@RequiredArgsConstructor
@Transactional
public class AttemptService {

        private final ExamAttemptRepository attemptRepository;

        private final UserRepository userRepository;

        private final ExamRepository examRepository;

        private final QuestionRepository questionRepository;

        private final AttemptAnswerRepository attemptAnswerRepository;

        private final IntegrityViolationRepository integrityViolationRepository;

        private final AnswerRepository answerRepository;

        private final ExamAttemptQuestionRepository examAttemptQuestionRepository;

        private final StorageService storageService;

        private final CompetencyBandRepository competencyBandRepository;

        private final ApprovalRequestRepository approvalRepository;

        private final ExamViolationRepository examViolationRepository;

        @org.springframework.beans.factory.annotation.Value("${app.retry-lock-duration-days:30}")
        private int retryLockDurationDays = 3;

        @org.springframework.beans.factory.annotation.Value("${app.override-lock-duration-days:7}")
        private int overrideLockDurationDays = 1;

        @Transactional(noRollbackFor = BadRequestException.class)
        public StartExamResponseDTO startExam(
                        StartExamRequestDTO request,
                        String username) {

                User candidate = userRepository.findByUsername(username)
                                .orElseGet(() -> userRepository.findAll().stream()
                                                .filter(u -> (u.getUsername() != null
                                                                && u.getUsername().equalsIgnoreCase(username)) ||
                                                                (u.getFullName() != null && u.getFullName()
                                                                                .equalsIgnoreCase(username)))
                                                .findFirst()
                                                .orElseGet(() -> {
                                                        if (username != null && username.contains("@")) {
                                                                String prefix = username.substring(0,
                                                                                username.indexOf("@"));
                                                                return userRepository.findByUsername(prefix)
                                                                                .orElseGet(() -> userRepository
                                                                                                .findAll().stream()
                                                                                                .filter(u -> u.getUsername() != null
                                                                                                                && u.getUsername()
                                                                                                                                .equalsIgnoreCase(
                                                                                                                                                prefix))
                                                                                                .findFirst()
                                                                                                .orElse(null));
                                                        }
                                                        return null;
                                                }));

                if (candidate == null && (username == null || "candidate".equalsIgnoreCase(username)
                                || "anonymousUser".equalsIgnoreCase(username))) {
                        candidate = userRepository.findByUsername("ravi")
                                        .orElseGet(() -> userRepository.findAll().stream()
                                                        .filter(u -> u.getRole() == UserRole.ROLE_CANDIDATE)
                                                        .findFirst()
                                                        .orElse(null));
                }

                if (candidate == null) {
                        String safeUsername = (username != null && !username.isBlank()) ? username : "candidate";
                        candidate = userRepository.save(User.builder()
                                        .username(safeUsername)
                                        .fullName(safeUsername)
                                        .role(UserRole.ROLE_CANDIDATE)
                                        .password(UUID.randomUUID().toString())
                                        .title("Candidate")
                                        .build());
                }

                Exam exam = examRepository.findById(request.getExamId())
                                .orElseThrow(() -> new ResourceNotFoundException("Exam not found."));

                if (exam.getStatus() != ExamStatus.ACTIVE) {
                        throw new BadRequestException("Exam is not active.");
                }

                List<ExamAttempt> allCandidateAttempts = attemptRepository
                                .findByCandidateIdOrderByCreatedAtDesc(candidate.getId());

                // 1. Check if candidate has ANY completed attempt for this exam/stack/title
                // within the lock period
                Optional<ExamAttempt> completedAttemptOpt = allCandidateAttempts.stream()
                                .filter(a -> a.getResultStatus() != ResultStatus.IN_PROGRESS
                                                && isSameExam(a.getExam(), exam))
                                .max(java.util.Comparator.comparing(
                                                com.oryfolks.certify.util.RetryLockEvaluator::resolveAttemptTimestamp,
                                                java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));

                if (completedAttemptOpt.isPresent()) {
                        ExamAttempt lastCompleted = completedAttemptOpt.get();

                        ApprovalRequest latestApproval = null;
                        if (candidate != null) {
                                String candidateIdStr = candidate.getId().toString();
                                String targetKey = exam != null ? candidateIdStr + ":" + exam.getId().toString()
                                                : candidateIdStr;

                                ApprovalRequest examApproval = findLatestApprovedUnlock(targetKey);
                                ApprovalRequest candidateApproval = targetKey.equals(candidateIdStr)
                                                ? null
                                                : findLatestApprovedUnlock(candidateIdStr);
                                latestApproval = com.oryfolks.certify.util.RetryLockEvaluator
                                                .pickLatestApproval(examApproval, candidateApproval);
                        }

                        LocalDateTime now = LocalDateTime.now();
                        com.oryfolks.certify.util.RetryLockEvaluator.LockEvaluation lockEval = com.oryfolks.certify.util.RetryLockEvaluator
                                        .evaluate(
                                                        lastCompleted,
                                                        allCandidateAttempts,
                                                        latestApproval,
                                                        retryLockDurationDays,
                                                        overrideLockDurationDays,
                                                        now);

                        if (lockEval.locked() && lockEval.nextEligibleDate() != null) {
                                LocalDateTime nextEligibleDate = lockEval.nextEligibleDate();
                                long displayDays = Math.max(1, lockEval.retryDaysLeft());

                                throw new BadRequestException(
                                                "You have already attempted this exam (" + exam.getTitle() + "). "
                                                                + "You can retake it after "
                                                                + nextEligibleDate.toLocalDate()
                                                                + " (" + displayDays + " day(s) remaining).");
                        }
                }

                // 2. If an in-progress attempt already exists, the candidate exited/closed
                // midway without submitting.
                // Terminate it immediately so a saved attempt cannot be reopened.
                Optional<ExamAttempt> existingInProgress = allCandidateAttempts.stream()
                                .filter(a -> a.getResultStatus() == ResultStatus.IN_PROGRESS
                                                && isSameExam(a.getExam(), exam))
                                .findFirst();

                if (existingInProgress.isPresent()) {
                        terminateAbandonedAttempt(existingInProgress.get(), "SESSION_ABANDONED");
                        throw new BadRequestException(
                                        "Your previous exam session for " + exam.getTitle()
                                                        + " was terminated because the exam was exited or closed midway. You cannot reopen a saved attempt.");
                }

                if (exam.getQuestionPool() != null && exam.getQuestionPool() > 0) {
                        List<Question> examOwnQuestions = questionRepository.findByExamId(exam.getId());
                        if (examOwnQuestions == null || examOwnQuestions.isEmpty()) {
                                examOwnQuestions = questionRepository.findByExamIdAndIsActiveTrue(exam.getId());
                        }
                        com.oryfolks.certify.util.ExamPoolEvaluator.PoolEligibility poolEligibility =
                                        com.oryfolks.certify.util.ExamPoolEvaluator.evaluate(exam, examOwnQuestions);
                        if (!poolEligibility.eligible()) {
                                deactivateExamForInsufficientPool(exam);
                                throw new BadRequestException(poolEligibility.ineligibilityReason());
                        }
                }

                List<Question> activeQuestions = fetchQuestionsForExam(exam);
                Integer requiredCount = exam.getPerAttempt();
                if (requiredCount == null) {
                        requiredCount = exam.getQuestionsPerAttempt();
                }
                int required = (requiredCount != null && requiredCount > 0) ? requiredCount : activeQuestions.size();

                if (activeQuestions.size() < required) {
                        required = activeQuestions.size();
                }

                List<Question> selectedQuestions = new ArrayList<>();
                if (required > 0 && !activeQuestions.isEmpty()) {
                        int easyTarget = 0;
                        int mediumTarget = 0;
                        int hardTarget = 0;

                        String diffMode = exam.getDifficultyMode() != null
                                        ? exam.getDifficultyMode().trim().toUpperCase()
                                        : "NONE";
                        if ("EASY".equalsIgnoreCase(diffMode)) {
                                easyTarget = required;
                        } else if ("MEDIUM".equalsIgnoreCase(diffMode)) {
                                mediumTarget = required;
                        } else if ("HARD".equalsIgnoreCase(diffMode)) {
                                hardTarget = required;
                        } else if ("MANUAL".equalsIgnoreCase(diffMode)) {
                                int bPct = exam.getBeginnerPct() != null ? exam.getBeginnerPct() : 40;
                                int iPct = exam.getIntermediatePct() != null ? exam.getIntermediatePct() : 40;
                                int aPct = exam.getAdvancedPct() != null ? exam.getAdvancedPct() : 20;
                                com.oryfolks.certify.util.DifficultyCalculator.DifficultyCounts counts = com.oryfolks.certify.util.DifficultyCalculator
                                                .calculateCounts(required, bPct, iPct, aPct);
                                easyTarget = counts.getBeginner();
                                mediumTarget = counts.getIntermediate();
                                hardTarget = counts.getAdvanced();
                        } else {
                                // Default / Auto-distribute: 50% Easy, 30% Medium, 20% Hard
                                easyTarget = (int) Math.round(required * 0.50);
                                mediumTarget = (int) Math.round(required * 0.30);
                                hardTarget = required - easyTarget - mediumTarget;
                        }

                        List<Question> easyPool = new ArrayList<>();
                        List<Question> mediumPool = new ArrayList<>();
                        List<Question> hardPool = new ArrayList<>();

                        for (Question q : activeQuestions) {
                                String diff = q.getDifficulty() != null ? q.getDifficulty().trim().toUpperCase()
                                                : "EASY";
                                if ("HARD".equals(diff)) {
                                        hardPool.add(q);
                                } else if ("MEDIUM".equals(diff)) {
                                        mediumPool.add(q);
                                } else {
                                        easyPool.add(q);
                                }
                        }

                        // Validate that each pool has sufficient questions
                        if (easyPool.size() < easyTarget) {
                                deactivateExamForInsufficientPool(exam);
                                throw new BadRequestException(String.format(
                                                "Unable to create exam.\nRequested:\nBeginner: %d\nAvailable:\nBeginner: %d\nPlease add %d more Beginner questions or adjust the difficulty distribution.",
                                                easyTarget, easyPool.size(), easyTarget - easyPool.size()));
                        }
                        if (mediumPool.size() < mediumTarget) {
                                deactivateExamForInsufficientPool(exam);
                                throw new BadRequestException(String.format(
                                                "Unable to create exam.\nRequested:\nIntermediate: %d\nAvailable:\nIntermediate: %d\nPlease add %d more Intermediate questions or adjust the difficulty distribution.",
                                                mediumTarget, mediumPool.size(), mediumTarget - mediumPool.size()));
                        }
                        if (hardPool.size() < hardTarget) {
                                deactivateExamForInsufficientPool(exam);
                                throw new BadRequestException(String.format(
                                                "Unable to create exam.\nRequested:\nAdvanced: %d\nAvailable:\nAdvanced: %d\nPlease add %d more Advanced questions or adjust the difficulty distribution.",
                                                hardTarget, hardPool.size(), hardTarget - hardPool.size()));
                        }

                        Collections.shuffle(easyPool);
                        Collections.shuffle(mediumPool);
                        Collections.shuffle(hardPool);

                        List<Question> selected = new ArrayList<>();
                        selected.addAll(easyPool.subList(0, easyTarget));
                        selected.addAll(mediumPool.subList(0, mediumTarget));
                        selected.addAll(hardPool.subList(0, hardTarget));

                        selectedQuestions = selected;
                }

                int bCount = 0;
                int iCount = 0;
                int aCount = 0;
                for (Question q : selectedQuestions) {
                        String diff = q.getDifficulty() != null ? q.getDifficulty().trim().toUpperCase() : "EASY";
                        if ("HARD".equals(diff)) {
                                aCount++;
                        } else if ("MEDIUM".equals(diff)) {
                                iCount++;
                        } else {
                                bCount++;
                        }
                }

                long beginnerTimeSeconds = bCount * 2L * 60L;
                long intermediateTimeSeconds = iCount * 5L * 60L;
                long advancedTimeSeconds = aCount * 10L * 60L;

                long totalSeconds = beginnerTimeSeconds + intermediateTimeSeconds + advancedTimeSeconds;
                if (totalSeconds == 0) {
                        long totalDurationSeconds = (long) (exam.getDurationMinutes() != null
                                        && exam.getDurationMinutes() > 0 ? exam.getDurationMinutes() : 45) * 60L;
                        beginnerTimeSeconds = totalDurationSeconds / 3;
                        intermediateTimeSeconds = totalDurationSeconds / 3;
                        advancedTimeSeconds = totalDurationSeconds - beginnerTimeSeconds - intermediateTimeSeconds;
                        totalSeconds = totalDurationSeconds;
                }

                ExamAttempt attempt = ExamAttempt.builder()
                                .candidate(candidate)
                                .exam(exam)
                                .score(0)
                                .resultStatus(ResultStatus.IN_PROGRESS)
                                .startTime(LocalDateTime.now())
                                .tabSwitchCount(0)
                                .beginnerTimeRemaining(beginnerTimeSeconds)
                                .intermediateTimeRemaining(intermediateTimeSeconds)
                                .advancedTimeRemaining(advancedTimeSeconds)
                                .remainingSeconds(totalSeconds)
                                .build();

                attempt = attemptRepository.save(attempt);

                List<ExamAttemptQuestion> attemptQuestions = new ArrayList<>();
                int order = 1;
                for (Question q : selectedQuestions) {
                        attemptQuestions.add(ExamAttemptQuestion.builder()
                                        .attempt(attempt)
                                        .question(q)
                                        .questionOrder(order++)
                                        .build());
                }
                examAttemptQuestionRepository.saveAll(attemptQuestions);

                return StartExamResponseDTO.builder()
                                .attemptId(attempt.getId())
                                .examId(exam.getId())
                                .examTitle(exam.getTitle())
                                .durationMinutes((int) (totalSeconds / 60))
                                .startTime(attempt.getStartTime())
                                .build();
        }

        public void recordTabSwitch(UUID attemptId) {

                ExamAttempt attempt = attemptRepository.findById(attemptId)
                                .orElseThrow(() -> new ResourceNotFoundException("Exam attempt not found."));

                attempt.setTabSwitchCount(attempt.getTabSwitchCount() + 1);

                attemptRepository.save(attempt);
        }

        public void recordViolation(
                        UUID attemptId,
                        String violationCode,
                        String metaDescription,
                        String timestampOffset,
                        MultipartFile snapshot) {

                // Find exam attempt
                ExamAttempt attempt = attemptRepository.findById(attemptId)
                                .orElseThrow(() -> new ResourceNotFoundException("Exam attempt not found."));

                if (attempt.getResultStatus() != ResultStatus.IN_PROGRESS) {
                        return;
                }

                String snapshotUrl = null;

                if (snapshot != null && !snapshot.isEmpty()) {
                        snapshotUrl = storageService.uploadFile(snapshot, "integrity-violations");
                }

                // Create integrity violation
                IntegrityViolation violation = IntegrityViolation.builder()
                                .attempt(attempt)
                                .violationCode(violationCode)
                                .metaDescription(metaDescription)
                                .timestampOffset(timestampOffset)
                                .snapshotUrl(snapshotUrl)
                                .build();

                integrityViolationRepository.save(violation);

        }

        private void validateSelectedOption(String selectedOption) {

                if (selectedOption == null) {
                        throw new BadRequestException("Selected option is required.");
                }

                switch (selectedOption.toUpperCase()) {
                        case "A":
                        case "B":
                        case "C":
                        case "D":
                                return;

                        default:
                                throw new BadRequestException(
                                                "Invalid selected option. Allowed values are A, B, C or D.");
                }
        }

        public static List<CompetencyBand> getDefaultCompetencyBands() {
                return getDefaultCompetencyBands(60);
        }

        public static List<CompetencyBand> getDefaultCompetencyBands(int passMark) {
                int p = Math.max(0, Math.min(95, passMark));
                int total = 100 - p + 1;
                int base = total / 5;
                int rem = total % 5;

                CompetencyLevel[] levels = {
                                CompetencyLevel.L5, CompetencyLevel.L4, CompetencyLevel.L3, CompetencyLevel.L2,
                                CompetencyLevel.L1
                };
                String[] titles = {
                                "Needs Training", "Beginner", "Intermediate", "Advanced", "Expert"
                };

                List<CompetencyBand> bands = new ArrayList<>();
                int cursor = p;
                for (int i = 0; i < 5; i++) {
                        int size = base + (i >= (5 - rem) ? 1 : 0);
                        int min = cursor;
                        int max = (i == 4) ? 100 : (cursor + size - 1);
                        bands.add(CompetencyBand.builder()
                                        .levelName(levels[i])
                                        .title(titles[i])
                                        .minScore(min)
                                        .maxScore(max)
                                        .build());
                        cursor = max + 1;
                }
                Collections.reverse(bands);
                return bands;
        }

        public static CompetencyLevel calculateLevel(int percentScore, int passMark, List<CompetencyBand> bands) {
                int clampedScore = Math.max(0, Math.min(100, percentScore));
                if (clampedScore < passMark) {
                        return null;
                }
                List<CompetencyBand> effectiveBands = (bands == null || bands.isEmpty())
                                ? getDefaultCompetencyBands(passMark)
                                : bands;

                List<CompetencyBand> sortedBands = effectiveBands.stream()
                                .filter(b -> b != null && b.getLevelName() != null
                                                && b.getMinScore() != null && b.getMaxScore() != null)
                                .sorted(Comparator.comparing(CompetencyBand::getLevelName))
                                .toList();

                if (sortedBands.isEmpty()) {
                        sortedBands = getDefaultCompetencyBands(passMark);
                }

                // Match directly against configured inclusive [minScore, maxScore] threshold
                // ranges
                for (CompetencyBand band : sortedBands) {
                        if (clampedScore >= band.getMinScore() && clampedScore <= band.getMaxScore()) {
                                return band.getLevelName();
                        }
                }

                // Fallback only if configured bands contain gaps around clampedScore
                CompetencyBand bestMatch = null;
                for (CompetencyBand band : sortedBands) {
                        if (band.getMinScore() <= clampedScore) {
                                if (bestMatch == null || band.getMinScore() > bestMatch.getMinScore()) {
                                        bestMatch = band;
                                }
                        }
                }
                if (bestMatch != null) {
                        return bestMatch.getLevelName();
                }

                return sortedBands.stream()
                                .min(Comparator.comparingInt(CompetencyBand::getMinScore))
                                .map(CompetencyBand::getLevelName)
                                .orElse(CompetencyLevel.L5);
        }

        public SubmitExamResponseDTO submitExam(
                        SubmitExamRequestDTO request,
                        String username) {

                // Find exam attempt
                ExamAttempt attempt = attemptRepository.findById(request.getAttemptId())
                                .orElseThrow(() -> new ResourceNotFoundException("Exam attempt not found."));

                // Find candidate with fallback matching
                User candidate = userRepository.findByUsername(username)
                                .orElseGet(() -> userRepository.findAll().stream()
                                                .filter(u -> (u.getFullName() != null
                                                                && u.getFullName().equalsIgnoreCase(username)) ||
                                                                (u.getUsername() != null && u.getUsername()
                                                                                .equalsIgnoreCase(username)))
                                                .findFirst()
                                                .orElse(attempt.getCandidate()));

                // Validate ownership with flexible candidate matching
                if (attempt.getCandidate() != null && candidate != null) {
                        boolean matchesId = attempt.getCandidate().getId().equals(candidate.getId());
                        boolean matchesUsername = attempt.getCandidate().getUsername() != null &&
                                        (attempt.getCandidate().getUsername().equalsIgnoreCase(username) ||
                                                        (candidate.getUsername() != null && attempt.getCandidate()
                                                                        .getUsername()
                                                                        .equalsIgnoreCase(candidate.getUsername())));
                        boolean matchesFullName = attempt.getCandidate().getFullName() != null &&
                                        (attempt.getCandidate().getFullName().equalsIgnoreCase(username) ||
                                                        (candidate.getFullName() != null && attempt.getCandidate()
                                                                        .getFullName()
                                                                        .equalsIgnoreCase(candidate.getFullName())));

                        if (!matchesId && !matchesUsername && !matchesFullName) {
                                throw new BadRequestException("You are not authorized to submit this exam.");
                        }
                }

                // Validate attempt status
                if (attempt.getResultStatus() != ResultStatus.IN_PROGRESS) {
                        return SubmitExamResponseDTO.builder()
                                        .attemptId(attempt.getId())
                                        .status(attempt.getResultStatus())
                                        .message("Exam was already submitted.")
                                        .submittedAt(attempt.getEndTime() != null ? attempt.getEndTime()
                                                        : LocalDateTime.now())
                                        .build();
                }

                // Save submitted answers if present
                if (request.getAnswers() != null && !request.getAnswers().isEmpty()) {
                        Set<UUID> uniqueQuestionIds = new HashSet<>();
                        List<AttemptAnswer> newAnswers = new ArrayList<>();
                        for (AnswerSubmission answer : request.getAnswers()) {
                                if (answer.getQuestionId() != null && answer.getSelectedOption() != null) {
                                        if (uniqueQuestionIds.add(answer.getQuestionId())) {
                                                Question question = questionRepository.findById(answer.getQuestionId())
                                                                .orElse(null);
                                                if (question != null) {
                                                        newAnswers.add(AttemptAnswer.builder()
                                                                        .attempt(attempt)
                                                                        .question(question)
                                                                        .selectedOption(answer.getSelectedOption())
                                                                        .build());
                                                }
                                        }
                                }
                        }
                        if (!newAnswers.isEmpty()) {
                                attemptAnswerRepository.deleteByAttemptId(attempt.getId());
                                attemptAnswerRepository.saveAll(newAnswers);
                        }
                }

                // Fetch all saved attempt answers for evaluation
                List<AttemptAnswer> savedAttemptAnswers = attemptAnswerRepository.findByAttemptId(attempt.getId());

                // Calculate score & level
                Exam exam = attempt.getExam();
                List<ExamAttemptQuestion> attemptQuestions = examAttemptQuestionRepository
                                .findByAttemptIdOrderByQuestionOrderAsc(attempt.getId());
                List<Question> questions = new ArrayList<>();
                if (attemptQuestions != null && !attemptQuestions.isEmpty()) {
                        for (ExamAttemptQuestion eq : attemptQuestions) {
                                questions.add(eq.getQuestion());
                        }
                } else {
                        questions = questionRepository.findByExamIdAndIsActiveTrue(exam.getId());
                        if (questions.isEmpty()) {
                                questions = questionRepository.findByExamId(exam.getId());
                        }
                        if (questions.isEmpty() && exam.getStack() != null && !exam.getStack().isBlank()) {
                                questions = questionRepository.findByStackIgnoreCaseAndIsActiveTrue(exam.getStack());
                                if (questions.isEmpty()) {
                                        questions = questionRepository.findByStackIgnoreCase(exam.getStack());
                                }
                        }
                } // end else (no attempt questions)

                int totalQuestions = 0;
                int correctCount = 0;

                for (Question q : questions) {
                        totalQuestions++; // 1 question = 1 point

                        String correct = q.getCorrectOption() != null ? q.getCorrectOption().trim() : "";
                        String userSelected = null;

                        Optional<AttemptAnswer> ansOpt = savedAttemptAnswers.stream()
                                        .filter(ans -> ans.getQuestion() != null
                                                        && ans.getQuestion().getId().equals(q.getId()))
                                        .findFirst();

                        if (ansOpt.isPresent() && ansOpt.get().getSelectedOption() != null) {
                                userSelected = ansOpt.get().getSelectedOption().trim();
                        } else {
                                Optional<Answer> aOpt = answerRepository.findByAttemptIdAndQuestionId(attempt.getId(),
                                                q.getId());
                                if (aOpt.isPresent() && aOpt.get().getSelectedOption() != null) {
                                        userSelected = aOpt.get().getSelectedOption().trim();
                                }
                        }

                        if (userSelected != null && !correct.isEmpty() && correct.equalsIgnoreCase(userSelected)) {
                                correctCount++;
                        }
                }

                // Sum correct question marks dynamically based on difficulty weighting
                double correctMarksSum = 0;
                for (Question q : questions) {
                        String correct = q.getCorrectOption() != null ? q.getCorrectOption().trim() : "";
                        String userSelected = null;

                        Optional<AttemptAnswer> ansOpt = savedAttemptAnswers.stream()
                                        .filter(ans -> ans.getQuestion() != null
                                                        && ans.getQuestion().getId().equals(q.getId()))
                                        .findFirst();

                        if (ansOpt.isPresent() && ansOpt.get().getSelectedOption() != null) {
                                userSelected = ansOpt.get().getSelectedOption().trim();
                        } else {
                                Optional<Answer> aOpt = answerRepository.findByAttemptIdAndQuestionId(attempt.getId(),
                                                q.getId());
                                if (aOpt.isPresent() && aOpt.get().getSelectedOption() != null) {
                                        userSelected = aOpt.get().getSelectedOption().trim();
                                }
                        }

                        if (userSelected != null && !correct.isEmpty() && correct.equalsIgnoreCase(userSelected)) {
                                correctMarksSum += exam.getQuestionMarks(q.getDifficulty(), questions);
                        }
                }

                int finalScore = (int) Math.round(correctMarksSum);
                Integer totMarksVal = exam.getTotalMarks() != null ? exam.getTotalMarks() : 100;
                finalScore = Math.min(finalScore, totMarksVal);
                attempt.setScore(finalScore);
                LocalDateTime now = LocalDateTime.now();
                attempt.setEndTime(now);
                attempt.setSubmittedAt(now);

                int percentScore = totMarksVal > 0 ? (int) Math.round((correctMarksSum / totMarksVal) * 100) : 0;
                percentScore = Math.min(percentScore, 100);

                attempt.setResultStatus(ResultStatus.SUBMITTED);
                attempt.setResultPublishStatus(ResultPublishStatus.PENDING);
                attempt.setAdminDecision("NONE");

                int passMark = exam.getPassMark() != null ? exam.getPassMark() : 60;
                List<CompetencyBand> bands = competencyBandRepository.findByExamId(exam.getId());
                if (bands == null || bands.isEmpty()) {
                        bands = getDefaultCompetencyBands();
                }
                CompetencyLevel calculatedLevel = calculateLevel(percentScore, passMark, bands);
                attempt.setAssignedLevel(calculatedLevel);
                attempt.setCompetencyLevel(calculatedLevel);

                attemptRepository.save(attempt);

                // Return response
                return SubmitExamResponseDTO.builder()
                                .attemptId(attempt.getId())
                                .status(attempt.getResultStatus())
                                .message("Exam submitted successfully.")
                                .submittedAt(attempt.getEndTime())
                                .build();

        }

        public Answer saveAnswer(
                        UUID attemptId,
                        AnswerSubmission submission) {

                ExamAttempt attempt = attemptRepository.findById(attemptId)
                                .orElseThrow(() -> new ResourceNotFoundException("Attempt not found."));

                if (attempt.getResultStatus() != ResultStatus.IN_PROGRESS) {
                        throw new BadRequestException("Exam attempt has ended or been terminated.");
                }

                Question question = questionRepository.findById(submission.getQuestionId())
                                .orElseThrow(() -> new ResourceNotFoundException("Question not found."));

                if (question.getExam() == null && attempt.getExam() != null) {
                        question.setExam(attempt.getExam());
                        questionRepository.save(question);
                }

                Optional<Answer> existing = answerRepository.findByAttemptIdAndQuestionId(
                                attemptId,
                                submission.getQuestionId());

                Answer answer;

                if (existing.isPresent()) {

                        answer = existing.get();
                        answer.setSelectedOption(submission.getSelectedOption());

                } else {

                        answer = Answer.builder()
                                        .attempt(attempt)
                                        .question(question)
                                        .selectedOption(submission.getSelectedOption())
                                        .build();

                }

                return answerRepository.save(answer);
        }

        private void terminateAbandonedAttempt(ExamAttempt attempt, String reason) {
                if (attempt == null || attempt.getResultStatus() != ResultStatus.IN_PROGRESS) {
                        return;
                }
                Exam exam = attempt.getExam();
                List<ExamAttemptQuestion> attemptQuestions = examAttemptQuestionRepository
                                .findByAttemptIdOrderByQuestionOrderAsc(attempt.getId());
                List<Question> questions = new ArrayList<>();
                if (attemptQuestions != null && !attemptQuestions.isEmpty()) {
                        for (ExamAttemptQuestion eq : attemptQuestions) {
                                if (eq.getQuestion() != null) {
                                        questions.add(eq.getQuestion());
                                }
                        }
                } else if (exam != null) {
                        questions = questionRepository.findByExamId(exam.getId());
                }

                List<Answer> savedAnswers = answerRepository.findByAttemptId(attempt.getId());
                double correctMarksSum = 0;
                for (Question q : questions) {
                        Optional<Answer> ansOpt = savedAnswers.stream()
                                        .filter(ans -> ans.getQuestion() != null
                                                        && ans.getQuestion().getId().equals(q.getId()))
                                        .findFirst();
                        if (ansOpt.isPresent()
                                        && q.getCorrectOption() != null
                                        && ansOpt.get().getSelectedOption() != null
                                        && q.getCorrectOption().trim()
                                                        .equalsIgnoreCase(ansOpt.get().getSelectedOption().trim())) {
                                correctMarksSum += exam != null ? exam.getQuestionMarks(q.getDifficulty(), questions)
                                                : 0;
                        }
                }

                int finalScore = (int) Math.round(correctMarksSum);
                Integer totMarksVal = (exam != null && exam.getTotalMarks() != null) ? exam.getTotalMarks() : 100;
                finalScore = Math.min(finalScore, totMarksVal);

                attempt.setScore(finalScore);
                attempt.setEndTime(LocalDateTime.now());
                attempt.setAssignedLevel(null);
                attempt.setResultStatus(ResultStatus.TERMINATED);
                attemptRepository.save(attempt);

                try {
                        attemptAnswerRepository.deleteByAttemptId(attempt.getId());
                        List<AttemptAnswer> attemptAnswers = new ArrayList<>();
                        for (Answer ans : savedAnswers) {
                                attemptAnswers.add(AttemptAnswer.builder()
                                                .attempt(attempt)
                                                .question(ans.getQuestion())
                                                .selectedOption(ans.getSelectedOption())
                                                .build());
                        }
                        attemptAnswerRepository.saveAll(attemptAnswers);
                } catch (Exception ignored) {
                }

                try {
                        long currentCount = examViolationRepository.countByAttemptId(attempt.getId());
                        ExamViolation violation = ExamViolation.builder()
                                        .attempt(attempt)
                                        .type(reason != null ? reason : "SESSION_ABANDONED")
                                        .strikeNumber((int) currentCount + 1)
                                        .description("Previous exam session was exited or closed midway and terminated.")
                                        .build();
                        examViolationRepository.save(violation);
                } catch (Exception ignored) {
                }
        }

        private void deactivateExamForInsufficientPool(Exam exam) {
                if (exam != null && exam.getStatus() == ExamStatus.ACTIVE) {
                        exam.setStatus(ExamStatus.INACTIVE);
                        examRepository.save(exam);
                }
        }

        private List<Question> fetchQuestionsForExam(Exam exam) {
                List<Question> questions = questionRepository.findByExamIdAndIsActiveTrue(exam.getId());
                if (questions.isEmpty() && exam.getStack() != null && !exam.getStack().isBlank()) {
                        questions = questionRepository.findByStackIgnoreCaseAndIsActiveTrue(exam.getStack());
                }
                if (questions.isEmpty()) {
                        questions = questionRepository.findByIsActiveTrue();
                }
                if (questions.isEmpty()) {
                        questions = seedStarterQuestions(exam);
                }
                return questions;
        }

        private List<Question> seedStarterQuestions(Exam exam) {
                String stackName = (exam.getStack() != null && !exam.getStack().isBlank()) ? exam.getStack()
                                : "General";
                List<Question> seeded = new ArrayList<>();

                Question q1 = Question.builder()
                                .exam(exam)
                                .stack(stackName)
                                .questionText("What is the primary characteristic of immutable data structures in "
                                                + stackName + "?")
                                .optionA("Their state cannot be modified after creation")
                                .optionB("They consume double the memory of mutable structures")
                                .optionC("They can only store integer types")
                                .optionD("They automatically garbage-collect references")
                                .correctOption("A")
                                .difficulty("EASY")
                                .marks(1)
                                .type("MCQ")
                                .level("L1")
                                .status("ACTIVE")
                                .isActive(true)
                                .build();

                Question q2 = Question.builder()
                                .exam(exam)
                                .stack(stackName)
                                .questionText("Which of the following best describes exception handling best practices in "
                                                + stackName + "?")
                                .optionA("Catch all exceptions silently with empty catch blocks")
                                .optionB("Catch specific exceptions and handle or rethrow with contextual detail")
                                .optionC("Avoid try-catch blocks entirely to maximize execution speed")
                                .optionD("Rethrow RuntimeExceptions as checked exceptions")
                                .correctOption("B")
                                .difficulty("MEDIUM")
                                .marks(2)
                                .type("MCQ")
                                .level("L3")
                                .status("ACTIVE")
                                .isActive(true)
                                .build();

                Question q3 = Question.builder()
                                .exam(exam)
                                .stack(stackName)
                                .questionText("What is the primary benefit of dependency injection in modular "
                                                + stackName + " applications?")
                                .optionA("Decouples components and enhances unit testability")
                                .optionB("Increases execution speed by pre-compiling bytecodes")
                                .optionC("Eliminates the need for object-oriented programming")
                                .optionD("Automatically encrypts network communications")
                                .correctOption("A")
                                .difficulty("MEDIUM")
                                .marks(2)
                                .type("MCQ")
                                .level("L3")
                                .status("ACTIVE")
                                .isActive(true)
                                .build();

                Question q4 = Question.builder()
                                .exam(exam)
                                .stack(stackName)
                                .questionText("In " + stackName
                                                + ", what is the purpose of asynchronous non-blocking I/O?")
                                .optionA("Allows threads to process other tasks while waiting for I/O operations")
                                .optionB("Forces all network packets to send synchronously")
                                .optionC("Disables multi-threading on the CPU core")
                                .optionD("Requires hard disk encryption for disk writes")
                                .correctOption("A")
                                .difficulty("HARD")
                                .marks(3)
                                .type("MCQ")
                                .level("L4")
                                .status("ACTIVE")
                                .isActive(true)
                                .build();

                Question q5 = Question.builder()
                                .exam(exam)
                                .stack(stackName)
                                .questionText("Which data structure provides constant O(1) average time complexity for key lookup operations?")
                                .optionA("Hash Table / Map")
                                .optionB("Singly Linked List")
                                .optionC("Binary Search Tree")
                                .optionD("Sorted Array")
                                .correctOption("A")
                                .difficulty("EASY")
                                .marks(1)
                                .type("MCQ")
                                .level("L2")
                                .status("ACTIVE")
                                .isActive(true)
                                .build();

                seeded.add(q1);
                seeded.add(q2);
                seeded.add(q3);
                seeded.add(q4);
                seeded.add(q5);

                return questionRepository.saveAll(seeded);
        }

        private ApprovalRequest findLatestApprovedUnlock(String targetId) {
                if (approvalRepository == null || targetId == null) {
                        return null;
                }
                List<ApprovalRequest> approvals = approvalRepository
                                .findByTypeAndTargetIdAndStatus("CANDIDATE_UNLOCK", targetId, "APPROVED");
                if (approvals != null && !approvals.isEmpty()) {
                        ApprovalRequest latest = null;
                        for (ApprovalRequest req : approvals) {
                                latest = com.oryfolks.certify.util.RetryLockEvaluator.pickLatestApproval(latest, req);
                        }
                        return latest;
                }
                return approvalRepository
                                .findFirstByTypeAndTargetIdAndStatusOrderByResolvedAtDesc(
                                                "CANDIDATE_UNLOCK", targetId, "APPROVED")
                                .orElse(null);
        }

        public static boolean isSameExam(Exam e1, Exam e2) {
                if (e1 == null || e2 == null)
                        return false;
                if (e1.getId() != null && e2.getId() != null) {
                        return e1.getId().equals(e2.getId());
                }

                String t1 = e1.getTitle() != null ? e1.getTitle().trim() : "";
                String t2 = e2.getTitle() != null ? e2.getTitle().trim() : "";
                if (!t1.isEmpty() && !t2.isEmpty()) {
                        return t1.equalsIgnoreCase(t2);
                }

                return false;
        }
}