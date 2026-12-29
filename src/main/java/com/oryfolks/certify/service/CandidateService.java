package com.oryfolks.certify.service;

import com.oryfolks.certify.dto.CandidateDashboardResponseDTO;
import com.oryfolks.certify.dto.CandidateProfileResponseDTO;
import com.oryfolks.certify.entity.User;
import com.oryfolks.certify.enums.ResultPublishStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.enums.CompetencyLevel;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.entity.CompetencyBand;
import com.oryfolks.certify.exception.ResourceNotFoundException;
import com.oryfolks.certify.exception.BadRequestException;
import com.oryfolks.certify.repository.ExamAttemptRepository;
import com.oryfolks.certify.repository.UserRepository;
import com.oryfolks.certify.repository.AttemptAnswerRepository;
import com.oryfolks.certify.repository.IntegrityViolationRepository;
import com.oryfolks.certify.repository.CompetencyBandRepository;
import com.oryfolks.certify.repository.ApprovalRequestRepository;
import com.oryfolks.certify.repository.ExamRepository;
import com.oryfolks.certify.entity.ApprovalRequest;
import com.oryfolks.certify.entity.Exam;
import org.springframework.beans.factory.annotation.Value;

import com.oryfolks.certify.dto.ResultResponseDTO;
import com.oryfolks.certify.dto.AttemptHistoryResponseDTO;
import com.oryfolks.certify.dto.AttemptDetailsResponseDTO;
import com.oryfolks.certify.dto.AttemptAnswerResponseDTO;
import com.oryfolks.certify.dto.IntegrityViolationResponseDTO;
import com.oryfolks.certify.entity.ExamAttempt;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.UUID;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CandidateService {

        private final UserRepository userRepository;

        private final ExamAttemptRepository attemptRepository;

        private final AttemptAnswerRepository attemptAnswerRepository;

        private final IntegrityViolationRepository integrityViolationRepository;

        private final CompetencyBandRepository competencyBandRepository;

        private final ApprovalRequestRepository approvalRepository;
        private final ExamRepository examRepository;

        @Value("${app.retry-lock-duration-days:3}")
        private int retryLockDurationDays;

        @Value("${app.override-lock-duration-days:1}")
        private int overrideLockDurationDays;

        private User findCandidate(String username) {
                if (username == null || username.isBlank() || "candidate".equalsIgnoreCase(username)
                                || "anonymousUser".equalsIgnoreCase(username)) {
                        Optional<User> ravi = userRepository.findByUsername("ravi");
                        if (ravi.isPresent())
                                return ravi.get();
                        List<User> all = userRepository.findAll();
                        for (User u : all) {
                                if (u.getRole() == UserRole.ROLE_CANDIDATE)
                                        return u;
                        }
                        if (!all.isEmpty())
                                return all.get(0);
                        throw new ResourceNotFoundException("Candidate username is required.");
                }
                // 1. Exact username
                Optional<User> opt = userRepository.findByUsername(username);
                if (opt.isPresent())
                        return opt.get();

                // 2. Case-insensitive match on username or full name
                List<User> all = userRepository.findAll();
                for (User u : all) {
                        if (u.getUsername() != null && u.getUsername().equalsIgnoreCase(username))
                                return u;
                        if (u.getFullName() != null && u.getFullName().equalsIgnoreCase(username))
                                return u;
                }

                // 3. Email prefix match if username is email
                if (username.contains("@")) {
                        String prefix = username.substring(0, username.indexOf("@"));
                        for (User u : all) {
                                if (u.getUsername() != null && (u.getUsername().equalsIgnoreCase(prefix) ||
                                                (u.getFullName() != null
                                                                && u.getFullName().equalsIgnoreCase(prefix)))) {
                                        return u;
                                }
                        }
                }

                // 4. Substring / partial match on username or full name
                for (User u : all) {
                        String lowerU = u.getUsername() != null ? u.getUsername().toLowerCase() : "";
                        String lowerF = u.getFullName() != null ? u.getFullName().toLowerCase() : "";
                        String lowerQuery = username.toLowerCase();
                        if ((!lowerU.isEmpty() && (lowerU.contains(lowerQuery) || lowerQuery.contains(lowerU))) ||
                                        (!lowerF.isEmpty() && (lowerF.contains(lowerQuery)
                                                        || lowerQuery.contains(lowerF)))) {
                                return u;
                        }
                }

                // 5. Fallback to default candidate if available
                Optional<User> raviFallback = userRepository.findByUsername("ravi");
                if (raviFallback.isPresent())
                        return raviFallback.get();
                for (User u : all) {
                        if (u.getRole() == UserRole.ROLE_CANDIDATE)
                                return u;
                }

                throw new ResourceNotFoundException("Candidate not found: " + username);
        }

        private boolean isCandidateMatch(User c1, User c2) {
                if (c1 == null || c2 == null)
                        return false;
                if (c1.getId() != null && c1.getId().equals(c2.getId()))
                        return true;
                if (c1.getUsername() != null && c2.getUsername() != null
                                && c1.getUsername().equalsIgnoreCase(c2.getUsername()))
                        return true;
                if (c1.getFullName() != null && c2.getFullName() != null
                                && c1.getFullName().equalsIgnoreCase(c2.getFullName()))
                        return true;
                return false;
        }

        private List<ExamAttempt> getCandidateAttempts(User candidate) {
                if (candidate == null)
                        return List.of();
                List<ExamAttempt> attemptsByCandidateId = attemptRepository
                                .findByCandidateIdOrderByCreatedAtDesc(candidate.getId());
                List<ExamAttempt> allAttempts = attemptRepository.findAllByOrderByCreatedAtDesc();

                Map<UUID, ExamAttempt> mergedMap = new LinkedHashMap<>();
                for (ExamAttempt a : attemptsByCandidateId) {
                        if (a != null && a.getId() != null) {
                                mergedMap.put(a.getId(), a);
                        }
                }
                for (ExamAttempt a : allAttempts) {
                        if (a != null && a.getId() != null && a.getCandidate() != null
                                        && isCandidateMatch(a.getCandidate(), candidate)) {
                                mergedMap.putIfAbsent(a.getId(), a);
                        }
                }
                List<ExamAttempt> sorted = new ArrayList<>(mergedMap.values());
                sorted.sort((a, b) -> {
                        LocalDateTime tA = com.oryfolks.certify.util.RetryLockEvaluator.resolveAttemptTimestamp(a);
                        LocalDateTime tB = com.oryfolks.certify.util.RetryLockEvaluator.resolveAttemptTimestamp(b);
                        if (tA == null && tB == null)
                                return 0;
                        if (tA == null)
                                return 1;
                        if (tB == null)
                                return -1;
                        return tB.compareTo(tA);
                });
                return sorted;
        }

        public CandidateDashboardResponseDTO getDashboard(String username) {

                // Find candidate
                User candidate = findCandidate(username);

                // Recent Attempts
                List<ExamAttempt> attempts = getCandidateAttempts(candidate);

                long totalAttempts = attempts.size();
                long inProgressAttempts = attempts.stream().filter(a -> a.getResultStatus() == ResultStatus.IN_PROGRESS)
                                .count();
                long submittedAttempts = attempts.stream().filter(a -> a.getResultStatus() == ResultStatus.SUBMITTED)
                                .count();
                long publishedResults = attempts.stream()
                                .filter(a -> a.getResultPublishStatus() == ResultPublishStatus.PUBLISHED).count();

                Map<String, ApprovalRequest> approvalMap = loadApprovalMap();
                Map<UUID, List<CompetencyBand>> bandsMap = loadBandsMap();

                List<AttemptHistoryResponseDTO> recentAttempts = attempts
                                .stream()
                                .limit(5)
                                .map(a -> mapAttemptHistory(a, attempts, approvalMap, bandsMap))
                                .toList();

                return CandidateDashboardResponseDTO.builder()
                                .fullName(candidate.getFullName())
                                .title(candidate.getTitle())
                                .totalAttempts(totalAttempts)
                                .inProgressAttempts(inProgressAttempts)
                                .submittedAttempts(submittedAttempts)
                                .publishedResults(publishedResults)
                                .recentAttempts(recentAttempts)
                                .build();
        }

        public CandidateProfileResponseDTO getProfile(String username) {

                User candidate = findCandidate(username);

                return CandidateProfileResponseDTO.builder()
                                .id(candidate.getId())
                                .username(candidate.getUsername())
                                .fullName(candidate.getFullName())
                                .build();
        }

        public List<AttemptHistoryResponseDTO> getMyAttempts(String username) {

                User candidate = findCandidate(username);

                List<ExamAttempt> attempts = getCandidateAttempts(candidate);
                Map<String, ApprovalRequest> approvalMap = loadApprovalMap();
                Map<UUID, List<CompetencyBand>> bandsMap = loadBandsMap();

                return attempts.stream()
                                .map(a -> mapAttemptHistory(a, attempts, approvalMap, bandsMap))
                                .toList();
        }

        public AttemptDetailsResponseDTO getAttemptDetails(
                        UUID attemptId,
                        String username) {

                ExamAttempt attempt = attemptRepository.findById(attemptId)
                                .orElseThrow(() -> new ResourceNotFoundException("Attempt not found."));

                boolean isAnonymousPrincipal = username == null || username.isBlank()
                                || "candidate".equalsIgnoreCase(username)
                                || "anonymousUser".equalsIgnoreCase(username);

                if (!isAnonymousPrincipal) {
                        User candidate = findCandidate(username);

                        // Security check
                        if (attempt.getCandidate() != null && candidate != null
                                        && !attempt.getCandidate().getId().equals(candidate.getId())) {
                                boolean matchesUsername = attempt.getCandidate().getUsername() != null
                                                && (attempt.getCandidate().getUsername().equalsIgnoreCase(candidate.getUsername())
                                                                || attempt.getCandidate().getUsername().equalsIgnoreCase(username));
                                boolean matchesFullName = attempt.getCandidate().getFullName() != null
                                                && (attempt.getCandidate().getFullName().equalsIgnoreCase(candidate.getFullName())
                                                                || attempt.getCandidate().getFullName().equalsIgnoreCase(username));
                                if (!matchesUsername && !matchesFullName) {
                                        throw new BadRequestException("You are not authorized to view this attempt.");
                                }
                        }
                }

                List<AttemptAnswerResponseDTO> answers = attemptAnswerRepository.findByAttemptId(attemptId)
                                .stream()
                                .map(answer -> AttemptAnswerResponseDTO.builder()
                                                .questionId(answer.getQuestion().getId())
                                                .questionText(answer.getQuestion().getQuestionText())
                                                .selectedOption(answer.getSelectedOption())
                                                .build())
                                .toList();

                List<IntegrityViolationResponseDTO> violations = integrityViolationRepository
                                .findByAttemptIdOrderByCreatedAtAsc(attemptId)
                                .stream()
                                .map(v -> IntegrityViolationResponseDTO.builder()
                                                .violationCode(v.getViolationCode())
                                                .metaDescription(v.getMetaDescription())
                                                .timestampOffset(v.getTimestampOffset())
                                                .snapshotUrl(v.getSnapshotUrl())
                                                .build())
                                .toList();

                boolean isRejected = "REJECTED".equalsIgnoreCase(attempt.getAdminDecision());
                boolean isAccepted = "CONFIRMED".equalsIgnoreCase(attempt.getAdminDecision())
                                || "ACCEPTED".equalsIgnoreCase(attempt.getAdminDecision())
                                || (!isRejected && attempt.getResultPublishStatus() == ResultPublishStatus.PUBLISHED
                                                && (attempt.getResultStatus() == ResultStatus.PASSED
                                                                || attempt.getResultStatus() == ResultStatus.FAILED));

                Integer finalScore = null;
                ResultStatus status = null;
                String levelStr = null;
                String levelTitle = null;
                List<AttemptAnswerResponseDTO> answersList = null;

                if (isAccepted) {
                        finalScore = attempt.getScore();
                        status = attempt.getResultStatus();
                        if (status == ResultStatus.PASSED || status == ResultStatus.FAILED) {
                                List<CompetencyBand> bands = attempt.getExam() != null
                                                ? competencyBandRepository.findByExamId(attempt.getExam().getId())
                                                : List.of();
                                CompetencyLevel effectiveLevel = resolveEffectiveLevel(attempt, bands);
                                CompetencyBand band = findMatchingBand(bands, effectiveLevel);
                                levelStr = effectiveLevel != null ? effectiveLevel.name() : "—";
                                levelTitle = effectiveLevel == null
                                                ? (status == ResultStatus.FAILED ? "Failed" : "—")
                                                : (band != null ? band.getTitle() : getDefaultLevelTitle(effectiveLevel));
                        } else {
                                levelStr = "—";
                                levelTitle = "Terminated";
                        }
                        answersList = answers;
                } else if (isRejected) {
                        status = ResultStatus.FAILED;
                        levelStr = "—";
                        levelTitle = "Rejected";
                } else {
                        levelStr = "—";
                        levelTitle = "Pending Review";
                }

                return AttemptDetailsResponseDTO.builder()
                                .attemptId(attempt.getId())
                                .examId(attempt.getExam().getId())
                                .examTitle(attempt.getExam().getTitle())
                                .stack(attempt.getExam().getStack())
                                .startedAt(attempt.getStartTime())
                                .submittedAt(attempt.getEndTime())
                                .score(finalScore)
                                .totalMarks(attempt.getExam() != null ? attempt.getExam().getTotalMarks() : 100)
                                .resultStatus(status)
                                .resultPublishStatus(attempt.getResultPublishStatus() != null
                                                ? attempt.getResultPublishStatus()
                                                : ResultPublishStatus.PENDING)
                                .assignedLevel(levelStr)
                                .assignedLevelTitle(levelTitle)
                                .answers(answersList)
                                .integrityViolations(violations)
                                .adminDecision(attempt.getAdminDecision())
                                .rejectionReason(attempt.getRejectionReason())
                                .build();
        }

        public List<ResultResponseDTO> getMyResults(String username) {
                User candidate = findCandidate(username);

                List<ExamAttempt> attempts = getCandidateAttempts(candidate);

                Map<UUID, List<CompetencyBand>> bandsMap = loadBandsMap();
                return attempts.stream()
                                .filter(a -> a.getResultStatus() != ResultStatus.IN_PROGRESS)
                                .map(attempt -> {
                                        boolean isRejected = "REJECTED".equalsIgnoreCase(attempt.getAdminDecision());
                                        boolean isAccepted = "CONFIRMED".equalsIgnoreCase(attempt.getAdminDecision())
                                                        || "ACCEPTED".equalsIgnoreCase(attempt.getAdminDecision())
                                                        || (!isRejected
                                                                        && attempt.getResultPublishStatus() == ResultPublishStatus.PUBLISHED
                                                                        && (attempt.getResultStatus() == ResultStatus.PASSED
                                                                                        || attempt.getResultStatus() == ResultStatus.FAILED));

                                        ResultStatus finalStatus = isRejected ? ResultStatus.FAILED
                                                        : attempt.getResultStatus();

                                        ResultResponseDTO.ResultResponseDTOBuilder builder = ResultResponseDTO.builder()
                                                        .attemptId(attempt.getId())
                                                        .examId(attempt.getExam().getId())
                                                        .examTitle(attempt.getExam().getTitle())
                                                        .stack(attempt.getExam().getStack())
                                                        .resultStatus(finalStatus)
                                                        .resultPublishStatus(attempt.getResultPublishStatus())
                                                        .adminDecision(attempt.getAdminDecision());

                                        if (isAccepted && attempt.getResultPublishStatus() == ResultPublishStatus.PUBLISHED) {
                                                List<CompetencyBand> bands = attempt.getExam() != null
                                                                ? bandsMap.get(attempt.getExam().getId())
                                                                : null;
                                                CompetencyLevel effectiveLevel = resolveEffectiveLevel(attempt, bands);
                                                builder.competencyLevel(effectiveLevel)
                                                                .publishedAt(attempt.getPublishedAt());
                                        } else if (isRejected) {
                                                builder.rejectionReason(attempt.getRejectionReason())
                                                                .publishedAt(attempt.getPublishedAt());
                                        } else {
                                                builder.competencyLevel(null).publishedAt(null);
                                        }

                                        return builder.build();
                                })
                                .toList();
        }

        private Map<String, ApprovalRequest> loadApprovalMap() {
                List<ApprovalRequest> candidateApprovals = approvalRepository != null
                                ? approvalRepository.findAll().stream()
                                                .filter(r -> r != null && "CANDIDATE_UNLOCK".equalsIgnoreCase(r.getType())
                                                                && "APPROVED".equalsIgnoreCase(r.getStatus()))
                                                .sorted((a, b) -> {
                                                        LocalDateTime tA = com.oryfolks.certify.util.RetryLockEvaluator
                                                                        .resolveApprovalTimestamp(a);
                                                        LocalDateTime tB = com.oryfolks.certify.util.RetryLockEvaluator
                                                                        .resolveApprovalTimestamp(b);
                                                        if (tA == null && tB == null)
                                                                return 0;
                                                        if (tA == null)
                                                                return 1;
                                                        if (tB == null)
                                                                return -1;
                                                        return tB.compareTo(tA);
                                                })
                                                .toList()
                                : List.of();
                Map<String, ApprovalRequest> map = new HashMap<>();
                for (ApprovalRequest req : candidateApprovals) {
                        if (req != null && req.getTargetId() != null && !map.containsKey(req.getTargetId())) {
                                map.put(req.getTargetId(), req);
                        }
                }
                return map;
        }

        private Map<UUID, List<CompetencyBand>> loadBandsMap() {
                Map<UUID, List<CompetencyBand>> map = new HashMap<>();
                if (competencyBandRepository != null) {
                        for (CompetencyBand cb : competencyBandRepository.findAll()) {
                                if (cb != null && cb.getExam() != null && cb.getExam().getId() != null) {
                                        map.computeIfAbsent(cb.getExam().getId(), k -> new ArrayList<>()).add(cb);
                                }
                        }
                }
                return map;
        }

        private AttemptHistoryResponseDTO mapAttemptHistory(ExamAttempt attempt) {
                return mapAttemptHistory(attempt, List.of(attempt), loadApprovalMap(), loadBandsMap());
        }

        private AttemptHistoryResponseDTO mapAttemptHistory(
                        ExamAttempt attempt,
                        List<ExamAttempt> candidateAttempts,
                        Map<String, ApprovalRequest> approvalMap,
                        Map<UUID, List<CompetencyBand>> bandsMap) {

                ApprovalRequest latestApproval = null;
                if (attempt.getCandidate() != null) {
                        String candidateIdStr = attempt.getCandidate().getId().toString();
                        String targetKey = attempt.getExam() != null
                                        ? candidateIdStr + ":" + attempt.getExam().getId().toString()
                                        : candidateIdStr;

                        ApprovalRequest examReq = approvalMap.get(targetKey);
                        ApprovalRequest candidateReq = targetKey.equals(candidateIdStr)
                                        ? null
                                        : approvalMap.get(candidateIdStr);
                        latestApproval = com.oryfolks.certify.util.RetryLockEvaluator
                                        .pickLatestApproval(examReq, candidateReq);
                }

                com.oryfolks.certify.util.RetryLockEvaluator.LockEvaluation lockEval = com.oryfolks.certify.util.RetryLockEvaluator
                                .evaluate(
                                                attempt,
                                                candidateAttempts,
                                                latestApproval,
                                                retryLockDurationDays,
                                                overrideLockDurationDays,
                                                LocalDateTime.now());

                boolean canAttempt = lockEval.canAttempt();
                int retryDaysLeft = lockEval.retryDaysLeft();

                boolean isRejected = "REJECTED".equalsIgnoreCase(attempt.getAdminDecision());
                boolean isAccepted = "CONFIRMED".equalsIgnoreCase(attempt.getAdminDecision())
                                || "ACCEPTED".equalsIgnoreCase(attempt.getAdminDecision())
                                || (!isRejected && attempt.getResultPublishStatus() == ResultPublishStatus.PUBLISHED
                                                && (attempt.getResultStatus() == ResultStatus.PASSED
                                                                || attempt.getResultStatus() == ResultStatus.FAILED));

                ResultStatus finalStatus = attempt.getResultStatus();
                String finalLevel = null;
                String finalLevelTitle = null;

                if (isAccepted) {
                        finalStatus = attempt.getResultStatus();
                        if (finalStatus == ResultStatus.PASSED || finalStatus == ResultStatus.FAILED) {
                                List<CompetencyBand> bands = attempt.getExam() != null
                                                ? bandsMap.get(attempt.getExam().getId())
                                                : null;
                                CompetencyLevel effectiveLevel = resolveEffectiveLevel(attempt, bands);
                                CompetencyBand band = findMatchingBand(bands, effectiveLevel);
                                finalLevel = effectiveLevel != null ? effectiveLevel.name() : "—";
                                finalLevelTitle = effectiveLevel == null
                                                ? (finalStatus == ResultStatus.FAILED ? "Failed" : "—")
                                                : (band != null ? band.getTitle() : getDefaultLevelTitle(effectiveLevel));
                        } else {
                                finalLevel = "—";
                                finalLevelTitle = "Terminated";
                        }
                } else if (isRejected) {
                        finalStatus = ResultStatus.FAILED;
                        finalLevel = "—";
                        finalLevelTitle = "Rejected";
                } else {
                        finalLevel = "—";
                        finalLevelTitle = "Pending Review";
                }

                return AttemptHistoryResponseDTO.builder()
                                .attemptId(attempt.getId())
                                .examId(attempt.getExam() != null ? attempt.getExam().getId() : null)
                                .examTitle(attempt.getExam() != null ? attempt.getExam().getTitle()
                                                : "Certification Exam")
                                .stack(attempt.getExam() != null ? attempt.getExam().getStack() : "General")
                                .startedAt(attempt.getStartTime())
                                .submittedAt(attempt.getEndTime())
                                .resultStatus(finalStatus)
                                .resultPublishStatus(attempt.getResultPublishStatus())
                                .assignedLevel(finalLevel)
                                .assignedLevelTitle(finalLevelTitle)
                                .canAttempt(canAttempt)
                                .retryDaysLeft(retryDaysLeft)
                                .build();
        }

        private CompetencyLevel resolveEffectiveLevel(ExamAttempt attempt, List<CompetencyBand> bands) {
                if (attempt == null || attempt.getResultStatus() == ResultStatus.FAILED) {
                        return null;
                }
                if (attempt.getAssignedLevel() != null) {
                        return attempt.getAssignedLevel();
                }
                if (attempt.getCompetencyLevel() != null) {
                        return attempt.getCompetencyLevel();
                }
                if (attempt.getExam() == null || attempt.getScore() == null) {
                        return null;
                }
                int totalMarks = attempt.getExam().getTotalMarks() != null ? attempt.getExam().getTotalMarks() : 100;
                int passMark = attempt.getExam().getPassMark() != null ? attempt.getExam().getPassMark() : 70;
                int scorePct = totalMarks > 0 ? (int) Math.round(((double) attempt.getScore() / totalMarks) * 100) : 0;
                List<CompetencyBand> effectiveBands = (bands != null && !bands.isEmpty())
                                ? bands
                                : AttemptService.getDefaultCompetencyBands();
                return AttemptService.calculateLevel(scorePct, passMark, effectiveBands);
        }

        private CompetencyBand findMatchingBand(List<CompetencyBand> bands, CompetencyLevel level) {
                if (bands == null || level == null) {
                        return null;
                }
                return bands.stream()
                                .filter(cb -> cb.getLevelName() == level)
                                .findFirst()
                                .orElse(null);
        }

        public List<Map<String, Object>> getNotifications(String username) {
                User candidate;
                try {
                        candidate = findCandidate(username);
                } catch (Exception e) {
                        return new ArrayList<>();
                }
                if (candidate == null) {
                        return new ArrayList<>();
                }

                List<ExamAttempt> attempts = attemptRepository.findByCandidateIdOrderByEndTimeDesc(candidate.getId());

                List<java.util.AbstractMap.SimpleEntry<LocalDateTime, Map<String, Object>>> entries = new ArrayList<>();
                LocalDateTime nowUtc = LocalDateTime.now(java.time.ZoneOffset.UTC);

                // Override notifications
                List<ApprovalRequest> approvedUnlocks = approvalRepository.findByTypeAndTargetIdStartingWithAndStatus(
                                "CANDIDATE_UNLOCK", candidate.getId().toString(), "APPROVED");
                for (ApprovalRequest req : approvedUnlocks) {
                        LocalDateTime approvedAt = req.getResolvedAt() != null ? req.getResolvedAt()
                                        : (req.getRequestedAt() != null ? req.getRequestedAt() : req.getCreatedAt());
                        if (approvedAt != null) {
                                LocalDateTime expiresAt = approvedAt.plusDays(overrideLockDurationDays);
                                String examTitle = "";
                                String[] parts = req.getTargetId().split(":");
                                if (parts.length > 1) {
                                        try {
                                                Optional<Exam> examOpt = examRepository
                                                                .findById(UUID.fromString(parts[1]));
                                                if (examOpt.isPresent()) {
                                                        examTitle = " for " + examOpt.get().getTitle();
                                                }
                                        } catch (Exception e) {
                                        }
                                }
                                if (nowUtc.isAfter(expiresAt)) {
                                        entries.add(buildCandidateNotification(
                                                        req.getId() + "-expired",
                                                        "Override Lock Expired",
                                                        "Your retry lock override period has expired" + examTitle
                                                                        + ". You are now locked from retrying.",
                                                        expiresAt));
                                } else {
                                        entries.add(buildCandidateNotification(
                                                        req.getId() + "-approved",
                                                        "Retry Approved",
                                                        "Your retry lock override request has been approved"
                                                                        + examTitle + ". Please retry before expiration.",
                                                        approvedAt));
                                }
                        }
                }

                for (ExamAttempt attempt : attempts) {
                        String examTitle = attempt.getExam() != null ? attempt.getExam().getTitle() : "Certification Exam";
                        LocalDateTime completionTime = attempt.getSubmittedAt() != null ? attempt.getSubmittedAt()
                                        : (attempt.getEndTime() != null ? attempt.getEndTime() : attempt.getCreatedAt());

                        // 1. Result published notification
                        if (attempt.getResultPublishStatus() == ResultPublishStatus.PUBLISHED) {
                                String desc;
                                if (attempt.getResultStatus() == ResultStatus.PASSED) {
                                        desc = "Congratulations! You passed the " + examTitle + " exam.";
                                } else if (attempt.getResultStatus() == ResultStatus.FAILED) {
                                        desc = "Your result for the " + examTitle + " exam has been published.";
                                } else {
                                        desc = "Your exam for " + examTitle + " has been processed.";
                                }
                                LocalDateTime publishedTs = attempt.getPublishedAt() != null
                                                ? attempt.getPublishedAt()
                                                : completionTime;
                                entries.add(buildCandidateNotification(
                                                attempt.getId().toString() + "-published",
                                                "Exam Result Published",
                                                desc,
                                                publishedTs));
                        }

                        // 1.5. Attempt completed / submitted notification (prior to result publish)
                        if (attempt.getResultStatus() != ResultStatus.IN_PROGRESS &&
                                        attempt.getResultStatus() != ResultStatus.TERMINATED &&
                                        attempt.getResultPublishStatus() != ResultPublishStatus.PUBLISHED) {
                                entries.add(buildCandidateNotification(
                                                attempt.getId().toString() + "-submitted",
                                                "Exam Completed",
                                                "Your exam attempt for " + examTitle + " has been successfully completed.",
                                                completionTime));
                        }

                        // 2. Terminated notification
                        if (attempt.getResultStatus() == ResultStatus.TERMINATED) {
                                entries.add(buildCandidateNotification(
                                                attempt.getId().toString() + "-terminated",
                                                "Exam Attempt Terminated",
                                                "Your attempt for " + examTitle + " was terminated due to integrity violations.",
                                                completionTime));
                        }

                        // 3. Attempt time expired / deadline reached notification (for active /
                        // in-progress attempts)
                        if (attempt.getResultStatus() == ResultStatus.IN_PROGRESS && attempt.getExam() != null) {
                                LocalDateTime startTime = attempt.getStartTime();
                                int duration = attempt.getExam().getDurationMinutes();
                                LocalDateTime deadlineTs = startTime != null ? startTime.plusMinutes(duration) : null;
                                if (deadlineTs != null && nowUtc.isAfter(deadlineTs)) {
                                        entries.add(buildCandidateNotification(
                                                        attempt.getId().toString() + "-expired",
                                                        "Exam Deadline Reached",
                                                        "The time limit for your " + examTitle + " exam has been reached.",
                                                        deadlineTs));
                                }
                        }
                }

                // Sort newest-first across all notification sources so timestamps never appear shuffled
                entries.sort((a, b) -> {
                        LocalDateTime tA = a.getKey();
                        LocalDateTime tB = b.getKey();
                        if (tA == null && tB == null) return 0;
                        if (tA == null) return 1;
                        if (tB == null) return -1;
                        return tB.compareTo(tA);
                });

                List<Map<String, Object>> notifs = new ArrayList<>(entries.size());
                for (java.util.AbstractMap.SimpleEntry<LocalDateTime, Map<String, Object>> entry : entries) {
                        notifs.add(entry.getValue());
                }
                return notifs;
        }

        private java.util.AbstractMap.SimpleEntry<LocalDateTime, Map<String, Object>> buildCandidateNotification(
                        String id, String title, String desc, LocalDateTime timestamp) {
                Map<String, Object> notif = new HashMap<>();
                notif.put("id", id);
                notif.put("title", title);
                notif.put("desc", desc);
                if (timestamp != null) {
                        notif.put("time", com.oryfolks.certify.config.JacksonConfig.formatUtc(timestamp));
                }
                notif.put("read", false);
                notif.put("unread", true);
                return new java.util.AbstractMap.SimpleEntry<>(timestamp, notif);
        }

        private String getDefaultLevelTitle(CompetencyLevel lvl) {
                if (lvl == null)
                        return "Intermediate";
                return switch (lvl) {
                        case L1 -> "Expert";
                        case L2 -> "Advanced";
                        case L3 -> "Intermediate";
                        case L4 -> "Beginner";
                        case L5 -> "Needs Training";
                };
        }
}