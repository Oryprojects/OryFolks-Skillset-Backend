package com.oryfolks.certify.controller;

import com.oryfolks.certify.entity.AccessAuditLog;
import com.oryfolks.certify.entity.ApprovalRequest;
import com.oryfolks.certify.entity.ExamAttempt;
import com.oryfolks.certify.entity.Exam;
import com.oryfolks.certify.entity.User;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.repository.AccessAuditLogRepository;
import com.oryfolks.certify.repository.ApprovalRequestRepository;
import com.oryfolks.certify.repository.ExamAttemptRepository;
import com.oryfolks.certify.repository.ExamRepository;
import com.oryfolks.certify.repository.UserRepository;
import com.oryfolks.certify.repository.CompetencyBandRepository;
import com.oryfolks.certify.response.ApiResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import com.oryfolks.certify.exception.BadRequestException;
import com.oryfolks.certify.entity.ExamAttemptQuestion;
import com.oryfolks.certify.repository.ExamAttemptQuestionRepository;
import com.oryfolks.certify.repository.QuestionRepository;
import com.oryfolks.certify.repository.AttemptAnswerRepository;
import com.oryfolks.certify.repository.AnswerRepository;
import com.oryfolks.certify.repository.SectionRepository;
import com.oryfolks.certify.repository.IntegrityViolationRepository;
import com.oryfolks.certify.repository.ExamViolationRepository;
import com.oryfolks.certify.repository.AIFlagRepository;
import com.oryfolks.certify.repository.RecordingSessionRepository;
import com.oryfolks.certify.entity.AttemptAnswer;
import com.oryfolks.certify.entity.Answer;
import com.oryfolks.certify.entity.Section;
import com.oryfolks.certify.entity.Question;
import com.oryfolks.certify.entity.CompetencyBand;
import com.oryfolks.certify.entity.IntegrityViolation;
import com.oryfolks.certify.entity.ExamViolation;
import com.oryfolks.certify.entity.AIFlag;
import com.oryfolks.certify.entity.RecordingSession;
import com.oryfolks.certify.enums.ResultPublishStatus;
import com.oryfolks.certify.enums.ResultStatus;
import com.oryfolks.certify.enums.CompetencyLevel;
import com.oryfolks.certify.util.AdminUserHelper;
import org.springframework.beans.factory.annotation.Value;

import java.security.Principal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AdminUserHelper adminUserHelper;

    @PostMapping("/link-microsoft")
    public ResponseEntity<?> linkMicrosoftAccount(@RequestBody com.oryfolks.certify.dto.LinkMicrosoftDTO request) {
        User user = userRepository.findById(UUID.fromString(request.getUserId()))
                .orElseThrow(() -> new RuntimeException("User not found"));
        user.setMicrosoftOid(request.getMicrosoftOid());
        user.setMicrosoftEmail(request.getMicrosoftEmail());
        userRepository.save(user);
        return ResponseEntity.ok(ApiResponse.success("Microsoft account linked successfully", null));
    }

    @Autowired
    private AccessAuditLogRepository auditLogRepository;

    @Autowired
    private ExamAttemptRepository attemptRepository;

    @Autowired
    private ApprovalRequestRepository approvalRepository;

    @Autowired
    private CompetencyBandRepository competencyBandRepository;

    @Autowired
    private QuestionRepository questionRepository;

    @Autowired
    private AttemptAnswerRepository attemptAnswerRepository;

    @Autowired
    private AnswerRepository answerRepository;

    @Autowired
    private SectionRepository sectionRepository;

    @Autowired
    private ExamRepository examRepository;

    @Autowired
    private IntegrityViolationRepository integrityViolationRepository;

    @Autowired
    private AIFlagRepository aiFlagRepository;

    @Autowired
    private ExamViolationRepository examViolationRepository;

    @Autowired
    private RecordingSessionRepository recordingSessionRepository;

    @Autowired
    private ExamAttemptQuestionRepository examAttemptQuestionRepository;

    @Value("${app.retry-lock-duration-days:3}")
    private int retryLockDurationDays;

    @Value("${app.override-lock-duration-days:1}")
    private int overrideLockDurationDays;

    @Value("${app.storage.local.upload-dir:uploads}")
    private String localUploadDir;

    @GetMapping("/candidates")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getCandidates(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String exam,
            @RequestParam(required = false) String locked,
            @RequestParam(required = false) String access) {

        List<User> candidates = userRepository.findByRole(UserRole.ROLE_CANDIDATE);
        List<Exam> activeExams = examRepository.findByStatus(ExamStatus.ACTIVE);

        List<ExamAttempt> allAttemptsList = attemptRepository != null
                ? attemptRepository.findAllByOrderByCreatedAtDesc()
                : List.of();
        Map<UUID, List<ExamAttempt>> attemptsByCandidate = allAttemptsList.stream()
                .filter(a -> a.getCandidate() != null && a.getCandidate().getId() != null)
                .collect(java.util.stream.Collectors.groupingBy(a -> a.getCandidate().getId()));

        List<ApprovalRequest> allApprovalsList = approvalRepository != null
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
        Map<String, ApprovalRequest> approvalByTarget = new HashMap<>();
        for (ApprovalRequest req : allApprovalsList) {
            if (req != null && req.getTargetId() != null && !approvalByTarget.containsKey(req.getTargetId())) {
                approvalByTarget.put(req.getTargetId(), req);
            }
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        for (User c : candidates) {
            List<ExamAttempt> attempts = attemptsByCandidate.getOrDefault(c.getId(), List.of());
            if (activeExams.isEmpty() && attempts.isEmpty()) {
                Map<String, Object> map = new HashMap<>();
                map.put("candidateId", c.getId().toString());
                map.put("candidateName", c.getFullName() != null ? c.getFullName() : c.getUsername());
                map.put("email", c.getUsername().contains("@") ? c.getUsername() : c.getUsername() + "@certify.com");
                map.put("examId", "");
                map.put("examTitle", "—");
                map.put("status", "NOT_STARTED");
                map.put("statusLabel", "Not Started");
                map.put("locked", false);
                map.put("overrideLockStatus", "UNLOCKED");
                map.put("retryOverrideApproved", false);
                map.put("adminDecision", "CONFIRMED");
                map.put("resultPublishStatus", "PUBLISHED");
                map.put("lastAttempt", null);
                map.put("startTime", null);
                map.put("endTime", null);
                map.put("durationMinutes", null);
                map.put("attemptId", null);
                map.put("questionCount", 0);
                rows.add(map);
            } else {
                if (!attempts.isEmpty()) {
                    for (ExamAttempt attempt : attempts) {
                        Map<String, Object> map = new HashMap<>();
                        map.put("candidateId", c.getId().toString());
                        map.put("attemptId", attempt.getId().toString());
                        map.put("candidateName", c.getFullName() != null ? c.getFullName() : c.getUsername());
                        map.put("email",
                                c.getUsername().contains("@") ? c.getUsername() : c.getUsername() + "@certify.com");
                        map.put("examId", attempt.getExam() != null ? attempt.getExam().getId().toString() : "");
                        map.put("examTitle",
                                attempt.getExam() != null ? attempt.getExam().getTitle() : "Certification Exam");
                        String statusName = attempt.getResultStatus() != null ? attempt.getResultStatus().name()
                                : "NOT_STARTED";
                        map.put("status", statusName);
                        String statusLabel;
                        switch (statusName) {
                            case "IN_PROGRESS":
                                statusLabel = "In Progress";
                                break;
                            case "SUBMITTED":
                                statusLabel = "Submitted";
                                break;
                            case "PASSED":
                                statusLabel = "Passed";
                                break;
                            case "FAILED":
                                statusLabel = "Failed";
                                break;
                            case "TERMINATED":
                                statusLabel = "Terminated";
                                break;
                            default:
                                statusLabel = statusName;
                                break;
                        }
                        map.put("statusLabel", statusLabel);
                        String candidateIdStr = c.getId().toString();
                        String targetKey = attempt.getExam() != null
                                ? candidateIdStr + ":" + attempt.getExam().getId().toString()
                                : candidateIdStr;
                        ApprovalRequest examReq = approvalByTarget.get(targetKey);
                        ApprovalRequest candidateReq = targetKey.equals(candidateIdStr)
                                ? null
                                : approvalByTarget.get(candidateIdStr);
                        ApprovalRequest targetReq = com.oryfolks.certify.util.RetryLockEvaluator
                                .pickLatestApproval(examReq, candidateReq);

                        com.oryfolks.certify.util.RetryLockEvaluator.LockEvaluation lockEval = com.oryfolks.certify.util.RetryLockEvaluator
                                .evaluate(
                                        attempt,
                                        attempts,
                                        targetReq,
                                        retryLockDurationDays,
                                        overrideLockDurationDays,
                                        LocalDateTime.now());

                        map.put("locked", lockEval.locked());
                        map.put("overrideLockStatus", lockEval.overrideActive()
                                ? "OVERRIDE_APPROVED"
                                : (lockEval.locked() ? "LOCKED" : "UNLOCKED"));
                        map.put("retryOverrideApproved", lockEval.overrideActive());
                        map.put("adminDecision",
                                attempt.getAdminDecision() != null ? attempt.getAdminDecision() : "PENDING");
                        map.put("resultPublishStatus",
                                attempt.getResultPublishStatus() != null ? attempt.getResultPublishStatus().name()
                                        : "PENDING");
                        map.put("lastAttempt",
                                attempt.getEndTime() != null ? attempt.getEndTime() : attempt.getCreatedAt());
                        map.put("startTime", attempt.getStartTime());
                        map.put("endTime", attempt.getEndTime());
                        map.put("durationMinutes",
                                attempt.getExam() != null ? attempt.getExam().getDurationMinutes() : null);
                        long qCount = attempt.getExam() != null ? attempt.getExam().getQuestionsPerAttempt() : 0;
                        map.put("questionCount", qCount);
                        rows.add(map);
                    }
                } else {
                    Exam defaultExam = !activeExams.isEmpty() ? activeExams.get(0) : null;
                    Map<String, Object> map = new HashMap<>();
                    map.put("candidateId", c.getId().toString());
                    map.put("attemptId", null);
                    map.put("candidateName", c.getFullName() != null ? c.getFullName() : c.getUsername());
                    map.put("email",
                            c.getUsername().contains("@") ? c.getUsername() : c.getUsername() + "@certify.com");
                    map.put("examId", defaultExam != null ? defaultExam.getId().toString() : "");
                    map.put("examTitle", defaultExam != null ? defaultExam.getTitle() : "—");
                    map.put("status", "NOT_STARTED");
                    map.put("statusLabel", "Not Started");
                    map.put("locked", false);
                    map.put("overrideLockStatus", "UNLOCKED");
                    map.put("retryOverrideApproved", false);
                    map.put("adminDecision", "CONFIRMED");
                    map.put("resultPublishStatus", "PUBLISHED");
                    map.put("lastAttempt", null);
                    map.put("startTime", null);
                    map.put("endTime", null);
                    map.put("durationMinutes", defaultExam != null ? defaultExam.getDurationMinutes() : null);
                    map.put("questionCount", defaultExam != null ? defaultExam.getQuestionsPerAttempt() : 0);
                    rows.add(map);
                }
            }
        }

        if (q != null && !q.isBlank()) {
            String query = q.toLowerCase();
            rows = rows.stream()
                    .filter(r -> r.get("candidateName") != null
                            && r.get("candidateName").toString().toLowerCase().contains(query)
                            || (r.get("email") != null && r.get("email").toString().toLowerCase().contains(query)))
                    .toList();
        }
        if (status != null && !status.isBlank()) {
            if ("COMPLETED".equalsIgnoreCase(status)) {
                rows = rows.stream().filter(r -> {
                    String s = r.get("status") != null ? r.get("status").toString() : "";
                    return "PASSED".equalsIgnoreCase(s) || "FAILED".equalsIgnoreCase(s)
                            || "TERMINATED".equalsIgnoreCase(s) || "SUBMITTED".equalsIgnoreCase(s);
                }).toList();
            } else {
                rows = rows.stream()
                        .filter(r -> r.get("status") != null && r.get("status").toString().equalsIgnoreCase(status))
                        .toList();
            }
        }
        if (exam != null && !exam.isBlank()) {
            rows = rows.stream().filter(r -> r.get("examTitle") != null
                    && r.get("examTitle").toString().toLowerCase().contains(exam.toLowerCase())).toList();
        }
        String lockVal = (access != null && !access.isBlank()) ? access : locked;
        if (lockVal != null && !lockVal.isBlank()) {
            boolean lockBool = Boolean.parseBoolean(lockVal) || "locked".equalsIgnoreCase(lockVal);
            rows = rows.stream().filter(r -> Boolean.TRUE.equals(r.get("locked")) == lockBool).toList();
        }

        // Sort candidates: Chronological order (latest attempt/activity first)
        List<Map<String, Object>> sortedRows = new ArrayList<>(rows);
        sortedRows.sort((a, b) -> {
            Object dtA = a.get("lastAttempt");
            if (dtA == null)
                dtA = a.get("endTime");
            if (dtA == null)
                dtA = a.get("startTime");

            Object dtB = b.get("lastAttempt");
            if (dtB == null)
                dtB = b.get("endTime");
            if (dtB == null)
                dtB = b.get("startTime");

            if (dtA == null && dtB == null) {
                // If neither has attempts, sort by candidate name or locked status
                boolean isLockedA = Boolean.TRUE.equals(a.get("locked"));
                boolean isLockedB = Boolean.TRUE.equals(b.get("locked"));
                if (isLockedA != isLockedB)
                    return isLockedA ? -1 : 1;
                return 0;
            }
            if (dtA == null)
                return 1; // candidates without attempt date go to the bottom
            if (dtB == null)
                return -1; // candidates with attempt date come first

            if (dtA instanceof LocalDateTime && dtB instanceof LocalDateTime) {
                return ((LocalDateTime) dtB).compareTo((LocalDateTime) dtA);
            }
            if (dtA instanceof java.util.Date && dtB instanceof java.util.Date) {
                return ((java.util.Date) dtB).compareTo((java.util.Date) dtA);
            }
            return dtB.toString().compareTo(dtA.toString());
        });
        rows = sortedRows;

        Map<String, Object> result = new HashMap<>();
        result.put("rows", rows);
        result.put("total", rows.size());
        return ResponseEntity.ok(ApiResponse.success("Candidates retrieved successfully", result));
    }

    @PostMapping("/candidates/{id}/lock-override/request")
    public ResponseEntity<ApiResponse<Map<String, Object>>> requestLockOverride(
            @PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> body,
            Principal principal) {

        User candidate = userRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Candidate not found: " + id));

        String examId = body != null ? body.get("examId") : null;
        String targetId = id.toString();
        if (examId != null && !examId.trim().isEmpty()) {
            targetId = id.toString() + ":" + examId.trim();
        }

        if (approvalRepository.findFirstByTargetIdAndStatus(targetId, "PENDING").isPresent()) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.error("An unlock approval request is already pending for this candidate."));
        }

        String note = body != null ? body.getOrDefault("note", "") : "";

        ApprovalRequest req = ApprovalRequest.builder()
                .id(UUID.randomUUID().toString())
                .type("CANDIDATE_UNLOCK")
                .label("Unlock candidate · "
                        + (candidate.getFullName() != null ? candidate.getFullName() : candidate.getUsername()))
                .targetId(targetId)
                .requestedBy(adminUserHelper.resolveAdminName(principal))
                .note(note)
                .status("PENDING")
                .requestedAt(java.time.LocalDateTime.now())
                .createdAt(java.time.LocalDateTime.now())
                .build();

        ApprovalRequest saved = approvalRepository.save(req);

        Map<String, Object> res = new HashMap<>();
        res.put("ok", true);
        res.put("approval", saved);
        return ResponseEntity.ok(ApiResponse.success("Lock override approval requested", res));
    }

    @PostMapping("/candidates/{candidateId}/override")
    public ResponseEntity<ApiResponse<Map<String, Object>>> approveOverride(
            @PathVariable UUID candidateId,
            @RequestBody(required = false) Map<String, Object> request,
            Principal principal) {

        Object eIdObj = request != null ? request.get("examId") : null;
        UUID examId = null;
        if (eIdObj != null) {
            try {
                examId = UUID.fromString(eIdObj.toString());
            } catch (Exception ignored) {
            }
        }

        User candidate = userRepository.findById(candidateId)
                .orElseThrow(() -> new RuntimeException("Candidate not found: " + candidateId));

        List<ExamAttempt> candAttempts = attemptRepository.findByCandidateIdOrderByCreatedAtDesc(candidateId);
        if (examId != null) {
            for (ExamAttempt a : candAttempts) {
                if (a.getExam() != null && examId.equals(a.getExam().getId())) {
                    a.setRetryOverrideApproved(true);
                    attemptRepository.save(a);
                }
            }
        } else {
            for (ExamAttempt a : candAttempts) {
                a.setRetryOverrideApproved(true);
                attemptRepository.save(a);
            }
        }

        String targetIdStr = (examId != null) ? (candidateId.toString() + ":" + examId.toString())
                : candidateId.toString();

        Optional<ApprovalRequest> pendingOpt = approvalRepository.findFirstByTypeAndTargetIdAndStatus(
                "CANDIDATE_UNLOCK", targetIdStr, "PENDING");
        if (!pendingOpt.isPresent()) {
            pendingOpt = approvalRepository.findFirstByTypeAndTargetIdAndStatus(
                    "CANDIDATE_UNLOCK", candidateId.toString(), "PENDING");
        }
        String adminName = adminUserHelper.resolveAdminName(principal);

        if (pendingOpt.isPresent()) {
            ApprovalRequest pending = pendingOpt.get();
            pending.setStatus("APPROVED");
            pending.setTargetId(targetIdStr);
            pending.setResolvedBy(adminName);
            pending.setResolvedAt(LocalDateTime.now());
            approvalRepository.save(pending);
        } else {
            ApprovalRequest req = ApprovalRequest.builder()
                    .id(UUID.randomUUID().toString())
                    .type("CANDIDATE_UNLOCK")
                    .label("Unlock candidate · "
                            + (candidate.getFullName() != null ? candidate.getFullName() : candidate.getUsername()))
                    .targetId(targetIdStr)
                    .requestedBy(adminName)
                    .status("APPROVED")
                    .requestedAt(LocalDateTime.now())
                    .resolvedAt(LocalDateTime.now())
                    .resolvedBy(adminName)
                    .createdAt(LocalDateTime.now())
                    .build();
            approvalRepository.save(req);
        }

        auditLogRepository.save(
                AccessAuditLog.builder()
                        .userName(adminName)
                        .action("Approved retry override for candidate: "
                                + (candidate.getFullName() != null ? candidate.getFullName() : candidate.getUsername()))
                        .module("Candidates")
                        .oldValue("LOCKED")
                        .newValue("OVERRIDE_APPROVED")
                        .build());

        Map<String, Object> responseMap = new HashMap<>();
        responseMap.put("candidateId", candidateId.toString());
        responseMap.put("candidateName", candidate.getFullName());
        responseMap.put("overrideLockStatus", "OVERRIDE_APPROVED");

        return ResponseEntity.ok(ApiResponse.success("Candidate unlocked successfully.", responseMap));
    }

    @GetMapping("/logs")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getAuditLogs(
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String user,
            Principal principal) {

        List<AccessAuditLog> logs = auditLogRepository.findAllByOrderByCreatedAtDesc();
        String currentAdminName = adminUserHelper.resolveAdminName(principal);

        for (AccessAuditLog log : logs) {
            String rawUser = log.getUserName();
            if (rawUser == null || rawUser.isBlank() || "Admin User".equalsIgnoreCase(rawUser)
                    || "admin".equalsIgnoreCase(rawUser)
                    || "aarav".equalsIgnoreCase(rawUser) || "Aarav Mehta".equalsIgnoreCase(rawUser)) {
                log.setUserName(currentAdminName);
            }
        }

        if (module != null && !module.isBlank()) {
            logs = logs.stream()
                    .filter(l -> l.getModule() != null && l.getModule().equalsIgnoreCase(module))
                    .toList();
        }
        if (user != null && !user.isBlank()) {
            logs = logs.stream()
                    .filter(l -> l.getUser() != null && l.getUser().toLowerCase().contains(user.toLowerCase()))
                    .toList();
        }

        Map<String, Object> result = new HashMap<>();
        result.put("rows", logs);
        result.put("total", logs.size());
        return ResponseEntity.ok(ApiResponse.success("Audit logs retrieved", result));
    }

    // ------------------------------------------------------------------ //
    // A2 Analytics & Attempt Review Endpoints
    // ------------------------------------------------------------------ //

    @GetMapping("/analytics/dashboard")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getDashboardAnalytics(
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(required = false) String startMonth,
            @RequestParam(required = false) String endMonth,
            @RequestParam(required = false) String month) {
        try {
            List<ExamAttempt> attempts;
            try {
                attempts = attemptRepository != null ? attemptRepository.findAllByOrderByCreatedAtDesc() : List.of();
            } catch (Exception e) {
                try {
                    attempts = attemptRepository != null ? attemptRepository.findAll() : List.of();
                } catch (Exception ex) {
                    attempts = new ArrayList<>();
                }
            }
            if (attempts == null)
                attempts = new ArrayList<>();

            LocalDateTime startDateTime = null;
            LocalDateTime endDateTime = null;

            if (startDate != null && !startDate.isBlank()) {
                try {
                    startDateTime = java.time.LocalDate.parse(startDate).atStartOfDay();
                } catch (Exception ignored) {
                }
            }
            if (endDate != null && !endDate.isBlank()) {
                try {
                    endDateTime = java.time.LocalDate.parse(endDate).atTime(23, 59, 59, 999999999);
                } catch (Exception ignored) {
                }
            }

            if (startMonth != null && !startMonth.isBlank()) {
                try {
                    startDateTime = java.time.YearMonth.parse(startMonth).atDay(1).atStartOfDay();
                } catch (Exception ignored) {
                }
            }
            if (endMonth != null && !endMonth.isBlank()) {
                try {
                    endDateTime = java.time.YearMonth.parse(endMonth).atEndOfMonth().atTime(23, 59, 59, 999999999);
                } catch (Exception ignored) {
                }
            }

            // Fallback for monthly filter if not provided yet
            if (startDateTime == null && endDateTime == null && month != null && !month.isBlank()) {
                try {
                    String[] parts = month.split("-");
                    int year = Integer.parseInt(parts[0]);
                    int mVal = Integer.parseInt(parts[1]);
                    java.time.YearMonth ym = java.time.YearMonth.of(year, mVal);
                    startDateTime = ym.atDay(1).atStartOfDay();
                    endDateTime = ym.atEndOfMonth().atTime(23, 59, 59, 999999999);
                } catch (Exception ignored) {
                }
            }

            final LocalDateTime finalStart = startDateTime;
            final LocalDateTime finalEnd = endDateTime;

            List<ExamAttempt> filteredAttempts = new ArrayList<>();
            for (ExamAttempt a : attempts) {
                if (a == null)
                    continue;
                LocalDateTime time = a.getCreatedAt() != null ? a.getCreatedAt() : a.getStartTime();
                if (finalStart != null && time != null && time.isBefore(finalStart))
                    continue;
                if (finalEnd != null && time != null && time.isAfter(finalEnd))
                    continue;
                filteredAttempts.add(a);
            }

            int totalAttempts = filteredAttempts.size();
            long passCount = 0;
            long failCount = 0;
            long needsReviewCount = 0;

            for (ExamAttempt a : filteredAttempts) {
                String decision = a.getAdminDecision();
                if ("CONFIRMED".equals(decision)) {
                    if (a.getResultStatus() == ResultStatus.PASSED) {
                        passCount++;
                    } else {
                        failCount++;
                    }
                } else if ("REJECTED".equals(decision)) {
                    failCount++;
                } else {
                    needsReviewCount++;
                }
            }

            double passRate = totalAttempts > 0 ? Math.round((double) passCount / totalAttempts * 1000.0) / 10.0 : 0.0;

            long totalExamsCount = examRepository != null ? examRepository.count() : 0;
            Map<String, Object> kpis = new HashMap<>();
            kpis.put("totalExams", totalExamsCount);
            kpis.put("totalAttempts", totalAttempts);
            kpis.put("passRate", passRate);
            kpis.put("needsReview", needsReviewCount);
            kpis.put("avgDurationMin", 42);

            Map<String, Integer> levelCounts = new HashMap<>();
            levelCounts.put("L1", 0);
            levelCounts.put("L2", 0);
            levelCounts.put("L3", 0);
            levelCounts.put("L4", 0);
            levelCounts.put("L5", 0);

            for (ExamAttempt a : filteredAttempts) {
                String decision = a.getAdminDecision();
                if ("CONFIRMED".equals(decision) && a.getResultStatus() == ResultStatus.PASSED) {
                    String lvl = a.getAssignedLevel() != null ? a.getAssignedLevel().name()
                            : (a.getCompetencyLevel() != null ? a.getCompetencyLevel().name() : null);
                    if (lvl != null && levelCounts.containsKey(lvl)) {
                        levelCounts.put(lvl, levelCounts.get(lvl) + 1);
                    }
                }
            }

            List<Map<String, Object>> levelDistribution = List.of(
                    Map.of("level", "L1", "count", levelCounts.get("L1")),
                    Map.of("level", "L2", "count", levelCounts.get("L2")),
                    Map.of("level", "L3", "count", levelCounts.get("L3")),
                    Map.of("level", "L4", "count", levelCounts.get("L4")),
                    Map.of("level", "L5", "count", levelCounts.get("L5")));

            List<Map<String, Object>> passRateSplit = List.of(
                    Map.of("name", "Pass", "value", (int) passCount),
                    Map.of("name", "Fail", "value", (int) failCount),
                    Map.of("name", "Needs Review", "value", (int) needsReviewCount));

            // Dynamically calculate attemptsByStack (pass/fail count for each stack)
            Set<String> allStacks = new LinkedHashSet<>(List.of("Java", "React", "Python", "Node", "SQL"));
            if (examRepository != null) {
                examRepository.findAll().forEach(e -> {
                    if (e != null && e.getStack() != null && !e.getStack().isBlank()) {
                        String stackName = e.getStack().trim();
                        boolean found = false;
                        for (String existing : allStacks) {
                            if (existing.equalsIgnoreCase(stackName)) {
                                found = true;
                                break;
                            }
                        }
                        if (!found) {
                            allStacks.add(stackName);
                        }
                    }
                });
            }
            for (ExamAttempt a : filteredAttempts) {
                if (a != null && a.getExam() != null && a.getExam().getStack() != null
                        && !a.getExam().getStack().isBlank()) {
                    String stackName = a.getExam().getStack().trim();
                    boolean found = false;
                    for (String existing : allStacks) {
                        if (existing.equalsIgnoreCase(stackName)) {
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        allStacks.add(stackName);
                    }
                }
            }

            Map<String, Map<String, Integer>> stackStats = new LinkedHashMap<>();
            for (String s : allStacks) {
                Map<String, Integer> stats = new HashMap<>();
                stats.put("pass", 0);
                stats.put("fail", 0);
                stackStats.put(s, stats);
            }

            for (ExamAttempt a : filteredAttempts) {
                if (a == null || a.getExam() == null || a.getExam().getStack() == null
                        || a.getExam().getStack().isBlank()) {
                    continue;
                }
                String sName = a.getExam().getStack().trim();
                String matchedKey = sName;
                for (String key : stackStats.keySet()) {
                    if (key.equalsIgnoreCase(sName)) {
                        matchedKey = key;
                        break;
                    }
                }
                stackStats.putIfAbsent(matchedKey, new HashMap<>(Map.of("pass", 0, "fail", 0)));
                Map<String, Integer> stats = stackStats.get(matchedKey);

                String decision = a.getAdminDecision();
                if ("CONFIRMED".equals(decision)) {
                    if (a.getResultStatus() == ResultStatus.PASSED) {
                        stats.put("pass", stats.get("pass") + 1);
                    } else {
                        stats.put("fail", stats.get("fail") + 1);
                    }
                } else if ("REJECTED".equals(decision)) {
                    stats.put("fail", stats.get("fail") + 1);
                }
            }

            List<Map<String, Object>> attemptsByStack = new ArrayList<>();
            for (Map.Entry<String, Map<String, Integer>> entry : stackStats.entrySet()) {
                attemptsByStack.add(Map.of(
                        "stack", entry.getKey(),
                        "pass", entry.getValue().get("pass"),
                        "fail", entry.getValue().get("fail")));
            }
            if (attemptsByStack.isEmpty()) {
                attemptsByStack = List.of(
                        Map.of("stack", "Java", "pass", 0, "fail", 0),
                        Map.of("stack", "React", "pass", 0, "fail", 0),
                        Map.of("stack", "Python", "pass", 0, "fail", 0),
                        Map.of("stack", "Node", "pass", 0, "fail", 0),
                        Map.of("stack", "SQL", "pass", 0, "fail", 0));
            }

            List<Map<String, Object>> needsReviewQueue = new ArrayList<>();
            for (ExamAttempt a : filteredAttempts) {
                if (a != null) {
                    try {
                        Map<String, Object> summary = mapAttemptSummary(a);
                        String r = String.valueOf(summary.get("result"));
                        if ("NEEDS_REVIEW".equalsIgnoreCase(r) || "IN_PROGRESS".equalsIgnoreCase(r)) {
                            needsReviewQueue.add(summary);
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (needsReviewQueue.size() >= 10)
                    break;
            }

            Map<String, Object> data = new HashMap<>();
            data.put("kpis", kpis);
            data.put("levelDistribution", levelDistribution);
            data.put("startDate", startDate);
            data.put("endDate", endDate);
            data.put("startMonth",
                    startDateTime != null
                            ? startDateTime.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM"))
                            : null);
            data.put("endMonth",
                    endDateTime != null ? endDateTime.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM"))
                            : null);
            data.put("levelMonth",
                    month != null ? month
                            : (startDate != null && startDate.length() >= 7 ? startDate.substring(0, 7)
                                    : java.time.LocalDate.now()
                                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM"))));
            data.put("passRateSplit", passRateSplit);
            data.put("attemptsByStack", attemptsByStack);
            data.put("needsReviewQueue", needsReviewQueue);

            return ResponseEntity.ok(ApiResponse.success("Dashboard analytics retrieved", data));
        } catch (Exception e) {
            System.err.println("Dashboard error: " + e.getMessage());
            Map<String, Object> fallback = new HashMap<>();
            fallback.put("kpis", Map.of("totalAttempts", 0, "passRate", 0, "needsReview", 0, "avgDurationMin", 0));
            fallback.put("levelDistribution", List.of());
            fallback.put("startDate", startDate);
            fallback.put("endDate", endDate);
            fallback.put("levelMonth",
                    java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM")));
            fallback.put("passRateSplit", List.of());
            fallback.put("attemptsByStack", List.of());
            fallback.put("needsReviewQueue", List.of());
            return ResponseEntity.ok(ApiResponse.success("Dashboard analytics retrieved (fallback)", fallback));
        }
    }

    @GetMapping("/attempts")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getAttempts(
            @RequestParam(required = false) String stack,
            @RequestParam(required = false) String level,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false, defaultValue = "false") boolean reviewOnly) {

        return fetchAttemptsInternal(stack, level, result, from, to, reviewOnly);
    }

    @GetMapping("/attempts/review")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getReviewAttempts(
            @RequestParam(required = false) String stack,
            @RequestParam(required = false) String level,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {

        return fetchAttemptsInternal(stack, level, result, from, to, true);
    }

    private ResponseEntity<ApiResponse<Map<String, Object>>> fetchAttemptsInternal(
            String stack, String level, String result, String from, String to, boolean reviewOnly) {
        try {
            List<ExamAttempt> attempts;
            try {
                attempts = attemptRepository != null ? attemptRepository.findAllByOrderByCreatedAtDesc() : List.of();
            } catch (Exception e) {
                try {
                    attempts = attemptRepository != null ? attemptRepository.findAll() : List.of();
                } catch (Exception ex) {
                    attempts = new ArrayList<>();
                }
            }
            if (attempts == null)
                attempts = new ArrayList<>();

            if (from != null && !from.isBlank()) {
                try {
                    java.time.LocalDate fromDate = java.time.LocalDate.parse(from);
                    attempts = attempts.stream().filter(a -> {
                        java.time.LocalDateTime dt = a != null
                                ? (a.getSubmittedAt() != null ? a.getSubmittedAt() : a.getCreatedAt())
                                : null;
                        return dt != null && !dt.toLocalDate().isBefore(fromDate);
                    }).toList();
                } catch (Exception ignored) {
                }
            }
            if (to != null && !to.isBlank()) {
                try {
                    java.time.LocalDate toDate = java.time.LocalDate.parse(to);
                    attempts = attempts.stream().filter(a -> {
                        java.time.LocalDateTime dt = a != null
                                ? (a.getSubmittedAt() != null ? a.getSubmittedAt() : a.getCreatedAt())
                                : null;
                        return dt != null && !dt.toLocalDate().isAfter(toDate);
                    }).toList();
                } catch (Exception ignored) {
                }
            }

            List<UUID> attemptIds = attempts.stream().map(ExamAttempt::getId).filter(Objects::nonNull).toList();
            Map<UUID, Integer> bulkFlagsMap = new HashMap<>();
            if (!attemptIds.isEmpty()) {
                if (integrityViolationRepository != null) {
                    try {
                        for (Object[] r : integrityViolationRepository.countByAttemptIdsGrouped(attemptIds)) {
                            UUID attId = (UUID) r[0];
                            Long cnt = (Long) r[1];
                            if (attId != null && cnt != null) {
                                bulkFlagsMap.put(attId, bulkFlagsMap.getOrDefault(attId, 0) + cnt.intValue());
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (examViolationRepository != null) {
                    try {
                        for (Object[] r : examViolationRepository.countByAttemptIdsGrouped(attemptIds)) {
                            UUID attId = (UUID) r[0];
                            Long cnt = (Long) r[1];
                            if (attId != null && cnt != null) {
                                bulkFlagsMap.put(attId, bulkFlagsMap.getOrDefault(attId, 0) + cnt.intValue());
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (aiFlagRepository != null) {
                    try {
                        for (Object[] r : aiFlagRepository.countByAttemptIdsGrouped(attemptIds)) {
                            UUID attId = (UUID) r[0];
                            Long cnt = (Long) r[1];
                            if (attId != null && cnt != null) {
                                bulkFlagsMap.put(attId, bulkFlagsMap.getOrDefault(attId, 0) + cnt.intValue());
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }

            Map<UUID, List<CompetencyBand>> examBandsCache = new HashMap<>();
            List<Map<String, Object>> rows = new ArrayList<>();
            for (ExamAttempt a : attempts) {
                if (a != null) {
                    try {
                        Map<String, Object> summary = mapAttemptSummary(a, bulkFlagsMap, examBandsCache);
                        if (summary != null && !summary.isEmpty()) {
                            rows.add(summary);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }

            // Status filtering (if specified)
            if ("REVIEWED".equalsIgnoreCase(result) || "CONFIRMED".equalsIgnoreCase(result)
                    || "REJECTED".equalsIgnoreCase(result)) {
                rows = rows.stream().filter(r -> {
                    String resStr = String.valueOf(r.get("result"));
                    return "CONFIRMED".equalsIgnoreCase(resStr) || "REJECTED".equalsIgnoreCase(resStr)
                            || "REVIEWED".equalsIgnoreCase(resStr) || "PUBLISHED".equalsIgnoreCase(resStr)
                            || "PASS".equalsIgnoreCase(resStr) || "FAIL".equalsIgnoreCase(resStr);
                }).toList();
            } else if ("NEEDS_REVIEW".equalsIgnoreCase(result) || "IN_PROGRESS".equalsIgnoreCase(result)) {
                rows = rows.stream().filter(r -> {
                    String resStr = String.valueOf(r.get("result"));
                    return "NEEDS_REVIEW".equalsIgnoreCase(resStr) || "IN_PROGRESS".equalsIgnoreCase(resStr);
                }).toList();
            } else if (result != null && !result.isBlank()) {
                rows = rows.stream().filter(r -> {
                    String resStr = String.valueOf(r.get("result"));
                    return result.equalsIgnoreCase(resStr);
                }).toList();
            }

            if (stack != null && !stack.isBlank()) {
                rows = rows.stream()
                        .filter(r -> r.get("stack") != null && stack.equalsIgnoreCase(String.valueOf(r.get("stack"))))
                        .toList();
            }
            if (level != null && !level.isBlank()) {
                rows = rows.stream()
                        .filter(r -> r.get("level") != null && level.equalsIgnoreCase(String.valueOf(r.get("level"))))
                        .toList();
            }

            // Sort: First all needs review exams display at top, then all reviewed exams
            Comparator<Map<String, Object>> attemptComparator = (a, b) -> {
                boolean isRevA = Boolean.TRUE.equals(a.get("isReviewed"));
                boolean isRevB = Boolean.TRUE.equals(b.get("isReviewed"));
                if (!isRevA && isRevB)
                    return -1;
                if (isRevA && !isRevB)
                    return 1;

                String dateA = a.get("submittedAt") != null ? a.get("submittedAt").toString() : "";
                String dateB = b.get("submittedAt") != null ? b.get("submittedAt").toString() : "";
                return dateB.compareTo(dateA);
            };

            List<Map<String, Object>> sortedRows = new ArrayList<>(rows);
            sortedRows.sort(attemptComparator);
            rows = sortedRows;

            Map<String, Object> res = new HashMap<>();
            res.put("rows", rows);
            res.put("total", rows.size());

            return ResponseEntity.ok(ApiResponse.success("Attempts retrieved", res));
        } catch (Exception e) {
            System.err.println("Attempts error: " + e.getMessage());
            Map<String, Object> res = new HashMap<>();
            res.put("rows", List.of());
            res.put("total", 0);
            return ResponseEntity.ok(ApiResponse.success("Attempts retrieved (fallback)", res));
        }
    }

    @GetMapping("/attempts/{id}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getAttemptById(@PathVariable UUID id) {
        ExamAttempt attempt = attemptRepository.findById(id).orElse(null);

        Map<String, Object> data = attempt != null ? mapAttemptSummary(attempt)
                : Map.of(
                        "id", id.toString(),
                        "candidate", "Candidate",
                        "exam", "Certification Exam",
                        "examTitle", "Certification Exam",
                        "stack", "General",
                        "level", "—",
                        "score", "—",
                        "result", "IN_PROGRESS");

        return ResponseEntity.ok(ApiResponse.success("Attempt details retrieved", data));
    }

    @GetMapping("/attempts/{id}/recording-url")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getRecordingUrl(
            @PathVariable UUID id,
            Principal principal) {

        String attemptLabel = "Proctoring Session Log";
        try {
            if (attemptRepository != null) {
                ExamAttempt a = attemptRepository.findById(id).orElse(null);
                if (a != null && a.getExam() != null) {
                    attemptLabel = (a.getCandidate() != null
                            ? (a.getCandidate().getFullName() != null ? a.getCandidate().getFullName()
                                    : a.getCandidate().getUsername())
                            : "Candidate")
                            + " - " + a.getExam().getTitle();
                }
            }
        } catch (Exception ignored) {
        }

        auditLogRepository.save(AccessAuditLog.builder()
                .userName(adminUserHelper.resolveAdminName(principal))
                .action("VIEW_PROCTORING_RECORDING")
                .module("Integrity Review")
                .oldValue("-")
                .newValue(attemptLabel)
                .build());

        Map<String, Object> res = new HashMap<>();
        res.put("accessLogged", true);
        res.put("expiresAt", new Date(System.currentTimeMillis() + 3600 * 1000).toString());

        // Look up the real RecordingSession for this attempt
        List<RecordingSession> sessions = recordingSessionRepository.findByAttemptId(id);
        ExamAttempt a = null;
        try {
            if (attemptRepository != null) {
                a = attemptRepository.findById(id).orElse(null);
            }
        } catch (Exception ignored) {
        }

        if (!sessions.isEmpty()) {
            // Prioritize COMPLETED sessions with a valid non-empty videoUrl, newest first
            RecordingSession session = sessions.stream()
                    .filter(s -> isValidVideoUrl(s.getVideoUrl()))
                    .min((first, second) -> {
                        boolean firstDone = "COMPLETED".equalsIgnoreCase(first.getStatus());
                        boolean secondDone = "COMPLETED".equalsIgnoreCase(second.getStatus());
                        if (firstDone != secondDone) {
                            return firstDone ? -1 : 1;
                        }
                        LocalDateTime t1 = first.getEndedAt() != null ? first.getEndedAt() : first.getStartedAt();
                        LocalDateTime t2 = second.getEndedAt() != null ? second.getEndedAt() : second.getStartedAt();
                        if (t1 == null && t2 == null) return 0;
                        if (t1 == null) return 1;
                        if (t2 == null) return -1;
                        return t2.compareTo(t1);
                    })
                    .orElseGet(() -> {
                        sessions.sort((first, second) -> {
                            if (first.getEndedAt() == null && second.getEndedAt() == null)
                                return 0;
                            if (first.getEndedAt() == null)
                                return 1;
                            if (second.getEndedAt() == null)
                                return -1;
                            return second.getEndedAt().compareTo(first.getEndedAt());
                        });
                        return sessions.get(0);
                    });
            String rawVideoUrl = session.getVideoUrl();
            String videoUrl = normalizeMediaUrl(rawVideoUrl);
            if (videoUrl.isBlank()) {
                videoUrl = findLocalFallbackRecordingUrl(id);
            }
            res.put("url", videoUrl);
            if (rawVideoUrl != null && rawVideoUrl.startsWith("https://") && !rawVideoUrl.equals(videoUrl)) {
                res.put("fallbackUrl", rawVideoUrl);
            }
            res.put("sessionId", session.getId());
            res.put("status", !videoUrl.isBlank() && "NOT_FOUND".equals(session.getStatus()) ? "COMPLETED" : session.getStatus());
            res.put("startedAt", session.getStartedAt() != null ? session.getStartedAt().toString() : null);
            res.put("endedAt", session.getEndedAt() != null ? session.getEndedAt().toString() : null);

            long durationSec = 0;
            if (session.getStartedAt() != null && session.getEndedAt() != null) {
                durationSec = Duration.between(session.getStartedAt(), session.getEndedAt()).getSeconds();
            } else if (a != null && a.getStartTime() != null) {
                LocalDateTime end = a.getSubmittedAt() != null ? a.getSubmittedAt() : a.getEndTime();
                if (end != null) {
                    durationSec = Duration.between(a.getStartTime(), end).getSeconds();
                }
            }
            if (durationSec > 0) {
                res.put("duration", durationSec);
                res.put("durationSeconds", durationSec);
            }
        } else {
            String localFallbackUrl = findLocalFallbackRecordingUrl(id);
            res.put("url", localFallbackUrl);
            res.put("sessionId", null);
            res.put("status", localFallbackUrl.isBlank() ? "NOT_FOUND" : "COMPLETED");
            if (a != null && a.getStartTime() != null) {
                LocalDateTime end = a.getSubmittedAt() != null ? a.getSubmittedAt() : a.getEndTime();
                if (end != null) {
                    long durationSec = Duration.between(a.getStartTime(), end).getSeconds();
                    if (durationSec > 0) {
                        res.put("duration", durationSec);
                        res.put("durationSeconds", durationSec);
                    }
                }
            }
        }

        return ResponseEntity.ok(ApiResponse.success("Recording URL retrieved", res));
    }

    @GetMapping("/attempts/{id}/flags")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getAttemptFlags(@PathVariable UUID id) {
        List<String> taxonomy = List.of(
                "FACE_NOT_VISIBLE", "MULTIPLE_FACES", "GAZE_AWAY", "TAB_SWITCH",
                "COPY_PASTE", "SECOND_DEVICE", "VOICE_DETECTED", "SCREEN_SHARE_LOST");

        LocalDateTime startedAt = null;
        if (recordingSessionRepository != null) {
            try {
                List<RecordingSession> sessions = recordingSessionRepository.findByAttemptId(id);
                if (sessions != null && !sessions.isEmpty()) {
                    sessions.sort((a, b) -> {
                        if (a.getStartedAt() == null)
                            return 1;
                        if (b.getStartedAt() == null)
                            return -1;
                        return a.getStartedAt().compareTo(b.getStartedAt());
                    });
                    startedAt = sessions.get(0).getStartedAt();
                }
            } catch (Exception ignored) {
            }
        }
        if (startedAt == null && attemptRepository != null) {
            try {
                ExamAttempt attempt = attemptRepository.findById(id).orElse(null);
                if (attempt != null) {
                    startedAt = attempt.getStartTime();
                }
            } catch (Exception ignored) {
            }
        }
        final LocalDateTime sessionStartTime = startedAt;

        List<IntegrityViolation> violations = integrityViolationRepository != null
                ? integrityViolationRepository.findByAttemptIdOrderByCreatedAtAsc(id)
                : List.of();
        List<AIFlag> aiFlags = aiFlagRepository != null
                ? aiFlagRepository.findByAttemptId(id)
                : List.of();
        List<ExamViolation> examViolations = examViolationRepository != null
                ? examViolationRepository.findByAttemptIdOrderByCreatedAtAsc(id)
                : List.of();

        List<Map<String, Object>> items = new ArrayList<>();
        int index = 1;

        if (violations != null) {
            for (IntegrityViolation v : violations) {
                Map<String, Object> item = new HashMap<>();
                item.put("id", v.getId() != null ? v.getId().toString() : ("flag-" + index));
                String code = v.getViolationCode() != null ? v.getViolationCode() : "TAB_SWITCH";
                item.put("type", code);

                int tSec = (sessionStartTime != null && v.getCreatedAt() != null)
                        ? (int) Math.max(0, Duration.between(sessionStartTime, v.getCreatedAt()).toSeconds())
                        : 0;

                item.put("tSec", tSec);
                item.put("timestampSec", tSec);
                item.put("severity", (code.contains("TAB") || code.contains("FACE")) ? "HIGH" : "MEDIUM");
                String readableDesc = getReadableDescription(code);
                item.put("note", readableDesc);
                item.put("description", readableDesc);
                item.put("thumbnail", normalizeMediaUrl(v.getSnapshotUrl()));
                items.add(item);
                index++;
            }
        }

        if (examViolations != null) {
            for (ExamViolation v : examViolations) {
                Map<String, Object> item = new HashMap<>();
                item.put("id", v.getId() != null ? v.getId().toString() : ("flag-" + index));
                String code = v.getType() != null ? v.getType() : "TAB_SWITCH";
                item.put("type", code);

                int tSec = (sessionStartTime != null && v.getCreatedAt() != null)
                        ? (int) Math.max(0, Duration.between(sessionStartTime, v.getCreatedAt()).toSeconds())
                        : 0;

                item.put("tSec", tSec);
                item.put("timestampSec", tSec);
                item.put("severity", (code.contains("TAB") || code.contains("FACE") || code.contains("BLUR")
                        || code.contains("RESIZE")) ? "HIGH" : "MEDIUM");
                String readableDesc = v.getDescription() != null ? v.getDescription() : getReadableDescription(code);
                item.put("note", readableDesc);
                item.put("description", readableDesc);
                item.put("thumbnail", normalizeMediaUrl(v.getSnapshotUrl()));
                items.add(item);
                index++;
            }
        }

        if (aiFlags != null) {
            for (AIFlag f : aiFlags) {
                Map<String, Object> item = new HashMap<>();
                item.put("id", f.getId() != null ? f.getId().toString() : ("flag-" + index));
                String type = f.getType() != null ? f.getType() : "GAZE_AWAY";
                item.put("type", type);

                int tSec = (sessionStartTime != null && f.getTimestamp() != null)
                        ? (int) Math.max(0, Duration.between(sessionStartTime, f.getTimestamp()).toSeconds())
                        : 0;

                item.put("tSec", tSec);
                item.put("timestampSec", tSec);
                item.put("severity", (f.getConfidence() != null && f.getConfidence() > 0.8) ? "HIGH" : "MEDIUM");
                String readableDesc = getReadableDescription(type);
                String note = readableDesc + " (Confidence: "
                        + Math.round((f.getConfidence() != null ? f.getConfidence() : 0.95) * 100) + "%)";
                item.put("note", note);
                item.put("description", note);
                item.put("thumbnail", normalizeMediaUrl(f.getSnapshotUrl()));
                items.add(item);
                index++;
            }
        }

        Map<String, Object> res = new HashMap<>();
        res.put("taxonomy", taxonomy);
        res.put("items", items);

        return ResponseEntity.ok(ApiResponse.success("Flags retrieved", res));
    }

    @GetMapping("/attempts/{id}/score")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getAttemptScore(@PathVariable UUID id) {
        try {
            ExamAttempt attempt = attemptRepository != null ? attemptRepository.findById(id).orElse(null) : null;
            if (attempt == null) {
                Map<String, Object> fallback = new HashMap<>();
                fallback.put("total", 0);
                fallback.put("maxTotal", 100);
                fallback.put("autoResult", "PASS");
                fallback.put("integrityPenaltyApplied", false);
                fallback.put("sections", List.of());
                return ResponseEntity.ok(ApiResponse.success("Score retrieved (fallback)", fallback));
            }

            List<AttemptAnswer> savedAnswers = attemptAnswerRepository != null
                    ? attemptAnswerRepository.findByAttemptId(id)
                    : List.of();
            List<Answer> fallbackAnswers = answerRepository != null
                    ? answerRepository.findByAttemptId(id)
                    : List.of();
            List<Section> examSections = (attempt.getExam() != null && sectionRepository != null)
                    ? sectionRepository.findByExamId(attempt.getExam().getId())
                    : List.of();

            List<Map<String, Object>> sectionScores = new ArrayList<>();
            int totalScore = 0;
            int maxTotal = 0;

            List<Question> questions = new ArrayList<>();
            List<ExamAttemptQuestion> attemptQuestions = examAttemptQuestionRepository != null
                    ? examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(id)
                    : List.of();
            if (attemptQuestions != null && !attemptQuestions.isEmpty()) {
                for (ExamAttemptQuestion eq : attemptQuestions) {
                    if (eq.getQuestion() != null)
                        questions.add(eq.getQuestion());
                }
            } else if (attempt.getExam() != null && questionRepository != null) {
                questions = questionRepository.findByExamId(attempt.getExam().getId());
                if (questions.isEmpty() && attempt.getExam().getStack() != null) {
                    questions = questionRepository.findByStackIgnoreCase(attempt.getExam().getStack());
                }
                if (questions.isEmpty()) {
                    questions = questionRepository.findByIsActiveTrue();
                }
            }

            Exam exam = attempt.getExam();
            Integer totMarksVal = (exam != null && exam.getTotalMarks() != null) ? exam.getTotalMarks() : 100;

            if (examSections == null || examSections.isEmpty()) {
                double sectionScoreDouble = 0;
                double sectionMaxDouble = 0;
                for (Question q : questions) {
                    double qMarks = (exam != null) ? exam.getQuestionMarks(q.getDifficulty(), questions) : 1.0;
                    sectionMaxDouble += qMarks;
                    String selectedOpt = resolveSelectedOption(q.getId(), savedAnswers, fallbackAnswers);
                    if (selectedOpt != null && q.getCorrectOption() != null
                            && q.getCorrectOption().trim().equalsIgnoreCase(selectedOpt)) {
                        sectionScoreDouble += qMarks;
                    }
                }
                Map<String, Object> secMap = new HashMap<>();
                secMap.put("name", "General");
                secMap.put("score", (int) Math.round(sectionScoreDouble));
                secMap.put("max", (int) Math.round(sectionMaxDouble));
                sectionScores.add(secMap);

                totalScore = (int) Math.round(sectionScoreDouble);
                maxTotal = totMarksVal;
            } else {
                double totalScoreDouble = 0;
                for (Section section : examSections) {
                    double sectionScoreDouble = 0;
                    double sectionMaxDouble = 0;
                    for (Question q : questions) {
                        if (q.getSection() != null && q.getSection().getId().equals(section.getId())) {
                            double qMarks = (exam != null) ? exam.getQuestionMarks(q.getDifficulty(), questions) : 1.0;
                            sectionMaxDouble += qMarks;
                            String selectedOpt = resolveSelectedOption(q.getId(), savedAnswers, fallbackAnswers);
                            if (selectedOpt != null && q.getCorrectOption() != null
                                    && q.getCorrectOption().trim().equalsIgnoreCase(selectedOpt)) {
                                sectionScoreDouble += qMarks;
                            }
                        }
                    }
                    Map<String, Object> secMap = new HashMap<>();
                    secMap.put("name", section.getName());
                    secMap.put("score", (int) Math.round(sectionScoreDouble));
                    secMap.put("max", (int) Math.round(sectionMaxDouble));
                    sectionScores.add(secMap);

                    totalScoreDouble += sectionScoreDouble;
                }
                totalScore = (int) Math.round(totalScoreDouble);
                maxTotal = totMarksVal;
            }

            totalScore = Math.min(totalScore, maxTotal);

            int passMark = (exam != null && exam.getPassMark() != null) ? exam.getPassMark() : 70;
            int finalScorePercent = maxTotal > 0 ? (int) Math.round(((double) totalScore / maxTotal) * 100) : 0;
            finalScorePercent = Math.min(finalScorePercent, 100);
            boolean isTerminated = attempt.getResultStatus() == ResultStatus.TERMINATED;
            boolean isRejected = "REJECTED".equalsIgnoreCase(attempt.getAdminDecision());
            boolean isTerminatedOrRejected = isTerminated || isRejected;
            boolean isPassScore = !isTerminatedOrRejected
                    && attempt.getResultStatus() != ResultStatus.FAILED
                    && (attempt.getResultStatus() == ResultStatus.PASSED || finalScorePercent >= passMark);
            String autoResult = isTerminated ? "TERMINATED" : (isPassScore ? "PASS" : "FAIL");

            String levelStr = "—";
            if (isPassScore && attempt.getResultStatus() != ResultStatus.IN_PROGRESS) {
                List<CompetencyBand> bands = resolveExamBands(exam);
                CompetencyLevel calculatedLevel = com.oryfolks.certify.service.AttemptService
                        .calculateLevel(finalScorePercent, passMark, bands);
                if (calculatedLevel == null) {
                    calculatedLevel = attempt.getAssignedLevel() != null
                            ? attempt.getAssignedLevel()
                            : attempt.getCompetencyLevel();
                }
                if (calculatedLevel != null) {
                    levelStr = calculatedLevel.name();
                }
            }

            Map<String, Object> scoreMap = new HashMap<>();
            scoreMap.put("total", totalScore);
            scoreMap.put("maxTotal", maxTotal);
            scoreMap.put("autoResult", autoResult);
            scoreMap.put("resultStatus", attempt.getResultStatus() != null ? attempt.getResultStatus().name() : null);
            scoreMap.put("level", levelStr);
            scoreMap.put("integrityPenaltyApplied", false);
            scoreMap.put("sections", sectionScores);

            return ResponseEntity.ok(ApiResponse.success("Score retrieved", scoreMap));
        } catch (Exception e) {
            Map<String, Object> fallback = new HashMap<>();
            fallback.put("total", 0);
            fallback.put("maxTotal", 100);
            fallback.put("autoResult", "FAIL");
            fallback.put("integrityPenaltyApplied", false);
            fallback.put("sections", List.of());
            return ResponseEntity.ok(ApiResponse.success("Score retrieved (fallback)", fallback));
        }
    }

    @PostMapping("/attempts/{id}/decision/confirm")
    public ResponseEntity<ApiResponse<Map<String, Object>>> confirmDecision(
            @PathVariable UUID id,
            @RequestBody Map<String, Object> payload,
            Principal principal) {

        ExamAttempt attempt = attemptRepository.findById(id).orElse(null);
        String finalResultStr = "NEEDS_REVIEW";
        if (attempt != null) {
            try {
                int finalScore = calculateAttemptScore(attempt);
                attempt.setScore(finalScore);

                int totMarksVal = attempt.getExam().getTotalMarks() != null ? attempt.getExam().getTotalMarks() : 100;
                int finalScorePercent = totMarksVal > 0 ? (int) Math.round(((double) finalScore / totMarksVal) * 100)
                        : 0;

                int passMark = (attempt.getExam() != null && attempt.getExam().getPassMark() != null)
                        ? attempt.getExam().getPassMark()
                        : 70;
                List<CompetencyBand> bands = resolveExamBands(attempt.getExam());
                CompetencyLevel calculatedLvl = com.oryfolks.certify.service.AttemptService
                        .calculateLevel(finalScorePercent, passMark, bands);
                attempt.setAssignedLevel(calculatedLvl);
                attempt.setCompetencyLevel(calculatedLvl);
                if (finalScorePercent >= passMark) {
                    attempt.setResultStatus(com.oryfolks.certify.enums.ResultStatus.PASSED);
                } else {
                    attempt.setResultStatus(com.oryfolks.certify.enums.ResultStatus.FAILED);
                }
                finalResultStr = attempt.getResultStatus().name();

                attempt.setAdminDecision("CONFIRMED");
                attempt.setResultPublishStatus(ResultPublishStatus.PUBLISHED);
                attempt.setPublishedAt(LocalDateTime.now());
                attemptRepository.save(attempt);
            } catch (Exception e) {
                System.err.println("Error grading attempt: " + e.getMessage());
            }
        }

        auditLogRepository.save(AccessAuditLog.builder()
                .userName(adminUserHelper.resolveAdminName(principal))
                .action("CONFIRM_ATTEMPT_RESULT")
                .module("Integrity Review")
                .oldValue("NEEDS_REVIEW")
                .newValue(finalResultStr)
                .build());

        Map<String, Object> res = Map.of("ok", true, "status", "CONFIRMED");
        return ResponseEntity.ok(ApiResponse.success("Result decision confirmed", res));
    }

    @PostMapping("/attempts/{id}/decision/reject")
    public ResponseEntity<ApiResponse<Map<String, Object>>> rejectDecision(
            @PathVariable UUID id,
            @RequestBody Map<String, Object> payload,
            Principal principal) {

        ExamAttempt attempt = attemptRepository.findById(id).orElse(null);
        if (attempt != null) {
            String reason = payload != null
                    ? payload.getOrDefault("note", payload.getOrDefault("reason", "")).toString()
                    : "";
            if (reason == null || reason.trim().isEmpty()) {
                return ResponseEntity.badRequest().body(ApiResponse.error("Rejection reason is mandatory"));
            }

            attempt.setAdminDecision("REJECTED");
            attempt.setRejectionReason(reason.trim());
            attempt.setResultStatus(com.oryfolks.certify.enums.ResultStatus.FAILED);
            attempt.setAssignedLevel(null);
            attempt.setCompetencyLevel(null);
            attempt.setResultPublishStatus(ResultPublishStatus.PUBLISHED);
            attempt.setPublishedAt(LocalDateTime.now());
            attemptRepository.save(attempt);

            auditLogRepository.save(AccessAuditLog.builder()
                    .userName(adminUserHelper.resolveAdminName(principal))
                    .action("REJECT_ATTEMPT_RESULT")
                    .module("Integrity Review")
                    .oldValue("NEEDS_REVIEW")
                    .newValue("FAILED (Rejected by Admin)")
                    .build());
        }

        Map<String, Object> res = Map.of("ok", true, "status", "REJECTED");
        return ResponseEntity.ok(ApiResponse.success("Result decision rejected", res));
    }

    @PostMapping("/attempts/{id}/decision/escalate")
    public ResponseEntity<ApiResponse<Map<String, Object>>> escalateDecision(
            @PathVariable UUID id,
            @RequestBody Map<String, Object> payload,
            Principal principal) {

        String note = payload != null ? payload.getOrDefault("note", "").toString() : "";

        approvalRepository.save(ApprovalRequest.builder()
                .type("FOUR_EYES_REVIEW")
                .label("Integrity Review Escalation · Attempt " + id)
                .targetId(id.toString())
                .requestedBy(adminUserHelper.resolveAdminName(principal))
                .note(note)
                .status("PENDING")
                .build());

        auditLogRepository.save(AccessAuditLog.builder()
                .userName(adminUserHelper.resolveAdminName(principal))
                .action("ESCALATE_FOR_SECOND_REVIEW")
                .module("Integrity Review")
                .oldValue("-")
                .newValue("Attempt: " + id)
                .build());

        Map<String, Object> res = Map.of("ok", true, "status", "ESCALATED");
        return ResponseEntity.ok(ApiResponse.success("Escalated for second review", res));
    }

    @GetMapping("/notifications")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getNotifications() {
        List<ApprovalRequest> pending = approvalRepository.findByStatusOrderByRequestedAtDesc("PENDING");

        List<ApprovalRequest> sortedPending = pending.stream()
                .sorted((a, b) -> {
                    LocalDateTime tsA = a.getRequestedAt() != null ? a.getRequestedAt() : a.getCreatedAt();
                    LocalDateTime tsB = b.getRequestedAt() != null ? b.getRequestedAt() : b.getCreatedAt();
                    if (tsA == null && tsB == null)
                        return 0;
                    if (tsA == null)
                        return 1;
                    if (tsB == null)
                        return -1;
                    return tsB.compareTo(tsA);
                })
                .toList();

        List<Map<String, Object>> notifs = sortedPending.stream().map(a -> {
            Map<String, Object> map = new HashMap<>();
            map.put("id", a.getId());
            map.put("title", a.getLabel());
            map.put("desc", "Requested by " + a.getRequestedBy()
                    + (a.getNote() != null && !a.getNote().isBlank() ? " · " + a.getNote() : ""));
            LocalDateTime effectiveTs = a.getRequestedAt() != null ? a.getRequestedAt()
                    : (a.getCreatedAt() != null ? a.getCreatedAt() : LocalDateTime.now(java.time.ZoneOffset.UTC));
            String isoUtc = com.oryfolks.certify.config.JacksonConfig.formatUtc(effectiveTs);
            map.put("time", isoUtc);
            map.put("read", Boolean.TRUE.equals(a.getIsRead()));

            map.put("ts", isoUtc);
            map.put("text", a.getLabel());
            if ("FOUR_EYES_REVIEW".equalsIgnoreCase(a.getType())) {
                map.put("type", "ESCALATION");
                map.put("attemptId", a.getTargetId());
            } else {
                map.put("type", "REVIEW");
            }
            return map;
        }).toList();

        return ResponseEntity.ok(ApiResponse.success("Notifications retrieved", notifs));
    }

    @PostMapping("/notifications/{id}/read")
    public ResponseEntity<ApiResponse<Map<String, Boolean>>> markNotificationRead(@PathVariable String id) {
        if ("all".equalsIgnoreCase(id)) {
            List<ApprovalRequest> pending = approvalRepository.findByStatusOrderByRequestedAtDesc("PENDING");
            for (ApprovalRequest req : pending) {
                req.setIsRead(true);
            }
            approvalRepository.saveAll(pending);
        } else {
            approvalRepository.findById(id).ifPresent(req -> {
                req.setIsRead(true);
                approvalRepository.save(req);
            });
        }
        return ResponseEntity.ok(ApiResponse.success("Notification read", Map.of("ok", true)));
    }

    @PostMapping("/notifications/read-all")
    public ResponseEntity<ApiResponse<Map<String, Boolean>>> markAllNotificationsRead() {
        List<ApprovalRequest> pending = approvalRepository.findByStatusOrderByRequestedAtDesc("PENDING");
        for (ApprovalRequest req : pending) {
            req.setIsRead(true);
        }
        approvalRepository.saveAll(pending);
        return ResponseEntity.ok(ApiResponse.success("All notifications marked as read", Map.of("ok", true)));
    }

    private Map<String, Object> mapAttemptSummary(ExamAttempt a) {
        return mapAttemptSummary(a, null, null);
    }

    private Map<String, Object> mapAttemptSummary(ExamAttempt a, Map<UUID, Integer> bulkFlagCounts) {
        return mapAttemptSummary(a, bulkFlagCounts, null);
    }

    private Map<String, Object> mapAttemptSummary(
            ExamAttempt a,
            Map<UUID, Integer> bulkFlagCounts,
            Map<UUID, List<CompetencyBand>> examBandsCache) {
        Map<String, Object> map = new HashMap<>();
        if (a == null)
            return map;
        try {
            map.put("id", a.getId() != null ? a.getId().toString() : UUID.randomUUID().toString());
            map.put("candidate",
                    a.getCandidate() != null
                            ? (a.getCandidate().getFullName() != null ? a.getCandidate().getFullName()
                                    : a.getCandidate().getUsername())
                            : "Candidate");
            map.put("email", a.getCandidate() != null ? a.getCandidate().getUsername() : "");
            String examTitle = (a.getExam() != null && a.getExam().getTitle() != null
                    && !a.getExam().getTitle().isBlank())
                            ? a.getExam().getTitle()
                            : "Certification Exam";
            String stack = (a.getExam() != null && a.getExam().getStack() != null && !a.getExam().getStack().isBlank())
                    ? a.getExam().getStack()
                    : "General";
            boolean isPublished = (a.getResultPublishStatus() == ResultPublishStatus.PUBLISHED);
            boolean isRejected = "REJECTED".equalsIgnoreCase(a.getAdminDecision());
            boolean isTerminated = (a.getResultStatus() == ResultStatus.TERMINATED);
            boolean isFailedStatus = (a.getResultStatus() == ResultStatus.FAILED);

            map.put("exam", examTitle);
            map.put("examTitle", examTitle);
            map.put("stack", stack);
            if (a.getExam() != null && a.getExam().getDurationMinutes() != null) {
                map.put("durationMin", a.getExam().getDurationMinutes());
                map.put("durationMinutes", a.getExam().getDurationMinutes());
            }
            int totalMarks = (a.getExam() != null && a.getExam().getTotalMarks() != null) ? a.getExam().getTotalMarks() : 100;
            map.put("totalMarks", totalMarks);
            map.put("totalScore", totalMarks);
            if (a.getStartTime() != null) {
                LocalDateTime end = a.getSubmittedAt() != null ? a.getSubmittedAt() : a.getEndTime();
                if (end != null) {
                    long durSec = Duration.between(a.getStartTime(), end).getSeconds();
                    map.put("actualDurationSeconds", Math.max(0, durSec));
                }
            }

            if (isPublished || (a.getScore() != null && a.getScore() > 0)) {
                int score = a.getScore() != null ? a.getScore() : 0;
                map.put("score", score);
            } else {
                map.put("score", "—");
            }

            String level = "NA";
            String resultStr = "NEEDS_REVIEW";
            String autoResult = "NEEDS_REVIEW";
            if (a.getResultStatus() != null
                    && a.getResultStatus() != com.oryfolks.certify.enums.ResultStatus.IN_PROGRESS) {
                int passMark = (a.getExam() != null && a.getExam().getPassMark() != null) ? a.getExam().getPassMark()
                        : 70;
                int scorePct = 0;
                if (!isRejected && !isTerminated) {
                    int calcScore = a.getScore() != null ? a.getScore() : calculateAttemptScore(a);
                    int totMarksVal = totalMarks;
                    scorePct = totMarksVal > 0 ? (int) Math.round(((double) calcScore / totMarksVal) * 100) : 0;
                }

                if (isTerminated) {
                    autoResult = "TERMINATED";
                } else if (isRejected || isFailedStatus) {
                    autoResult = "FAIL";
                } else {
                    autoResult = (a.getResultStatus() == ResultStatus.PASSED || scorePct >= passMark) ? "PASS" : "FAIL";
                }

                boolean isReviewed = isPublished ||
                        (a.getAdminDecision() != null && !a.getAdminDecision().isBlank()
                                && !"NONE".equalsIgnoreCase(a.getAdminDecision())
                                && !"PENDING".equalsIgnoreCase(a.getAdminDecision()));

                if (isTerminated) {
                    resultStr = "TERMINATED";
                } else if (isRejected || isFailedStatus) {
                    resultStr = "FAIL";
                } else if (isReviewed) {
                    resultStr = (a.getResultStatus() == com.oryfolks.certify.enums.ResultStatus.PASSED
                            || scorePct >= passMark) ? "PASS" : "FAIL";
                } else if ("FAIL".equals(autoResult)) {
                    resultStr = "FAIL";
                } else {
                    resultStr = "NEEDS_REVIEW";
                }

                boolean isEligibleForLevel = !isRejected && !isTerminated && !isFailedStatus
                        && !"FAIL".equals(resultStr) && !"FAIL".equals(autoResult)
                        && scorePct >= passMark;
                if (isEligibleForLevel) {
                    CompetencyLevel resolvedLevel = a.getAssignedLevel() != null ? a.getAssignedLevel()
                            : a.getCompetencyLevel();
                    if (resolvedLevel == null) {
                        resolvedLevel = com.oryfolks.certify.service.AttemptService.calculateLevel(
                                scorePct, passMark, resolveExamBands(a.getExam(), examBandsCache));
                    }
                    if (resolvedLevel != null) {
                        level = resolvedLevel.name();
                    }
                }
            }
            map.put("level", level);
            map.put("result", resultStr);
            map.put("autoResult", autoResult);
            map.put("rawResultStatus", a.getResultStatus() != null ? a.getResultStatus().name() : "IN_PROGRESS");

            map.put("submittedAt", a.getSubmittedAt() != null ? a.getSubmittedAt().toString()
                    : (a.getEndTime() != null ? a.getEndTime().toString()
                            : (a.getCreatedAt() != null ? a.getCreatedAt().toString() : new Date().toString())));

            map.put("adminDecision", a.getAdminDecision() != null ? a.getAdminDecision() : "NONE");
            map.put("resultPublishStatus",
                    a.getResultPublishStatus() != null ? a.getResultPublishStatus().name() : "DRAFT");
            boolean isRev = isPublished || (a.getAdminDecision() != null && !a.getAdminDecision().isBlank()
                    && !"NONE".equalsIgnoreCase(a.getAdminDecision()));
            map.put("isReviewed", isRev);
            map.put("publishedAt", a.getPublishedAt() != null ? a.getPublishedAt().toString() : null);
            map.put("reviewedDate", a.getPublishedAt() != null ? a.getPublishedAt().toString() : null);
            map.put("rejectionReason", a.getRejectionReason() != null ? a.getRejectionReason() : "");

            int flagsCount = 0;
            if (a.getId() != null) {
                if (bulkFlagCounts != null) {
                    flagsCount = bulkFlagCounts.getOrDefault(a.getId(), 0);
                } else {
                    if (integrityViolationRepository != null) {
                        try {
                            flagsCount += (int) integrityViolationRepository.countByAttemptId(a.getId());
                        } catch (Exception ignored) {
                        }
                    }
                    if (examViolationRepository != null) {
                        try {
                            flagsCount += (int) examViolationRepository.countByAttemptId(a.getId());
                        } catch (Exception ignored) {
                        }
                    }
                    if (aiFlagRepository != null) {
                        try {
                            flagsCount += (int) aiFlagRepository.countByAttemptId(a.getId());
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            if (flagsCount == 0 && a.getTabSwitchCount() != null && a.getTabSwitchCount() > 0) {
                flagsCount = a.getTabSwitchCount();
            }

            map.put("flagCount", flagsCount);
            map.put("flagsCount", flagsCount);
            return map;
        } catch (Exception e) {
            System.err.println("mapAttemptSummary error: " + e.getMessage());
            return map;
        }
    }

    private List<CompetencyBand> resolveExamBands(Exam exam) {
        return resolveExamBands(exam, null);
    }

    private List<CompetencyBand> resolveExamBands(Exam exam, Map<UUID, List<CompetencyBand>> examBandsCache) {
        List<CompetencyBand> bands = null;
        if (exam != null) {
            UUID examId = exam.getId();
            if (examBandsCache != null && examId != null && examBandsCache.containsKey(examId)) {
                bands = examBandsCache.get(examId);
            } else {
                if (competencyBandRepository != null && examId != null) {
                    bands = competencyBandRepository.findByExamId(examId);
                }
                if (bands == null || bands.isEmpty()) {
                    bands = exam.getCompetencyBands();
                }
                if (examBandsCache != null && examId != null) {
                    examBandsCache.put(examId, bands != null ? bands : List.of());
                }
            }
        }
        if (bands == null || bands.isEmpty()) {
            return com.oryfolks.certify.service.AttemptService.getDefaultCompetencyBands();
        }
        return bands;
    }

    private String resolveSelectedOption(UUID questionId, List<AttemptAnswer> aaList, List<Answer> aList) {
        if (questionId == null) {
            return null;
        }
        if (aaList != null) {
            Optional<AttemptAnswer> aaOpt = aaList.stream()
                    .filter(ans -> ans.getQuestion() != null && ans.getQuestion().getId().equals(questionId))
                    .findFirst();
            if (aaOpt.isPresent() && aaOpt.get().getSelectedOption() != null) {
                return aaOpt.get().getSelectedOption().trim();
            }
        }
        if (aList != null) {
            Optional<Answer> aOpt = aList.stream()
                    .filter(ans -> ans.getQuestion() != null && ans.getQuestion().getId().equals(questionId))
                    .findFirst();
            if (aOpt.isPresent() && aOpt.get().getSelectedOption() != null) {
                return aOpt.get().getSelectedOption().trim();
            }
        }
        return null;
    }

    private int calculateAttemptScore(ExamAttempt attempt) {
        if (attempt == null || attempt.getExam() == null)
            return 0;
        List<AttemptAnswer> aaList = attemptAnswerRepository != null
                ? attemptAnswerRepository.findByAttemptId(attempt.getId())
                : List.of();
        List<Answer> aList = answerRepository != null ? answerRepository.findByAttemptId(attempt.getId()) : List.of();

        List<Question> questions = new ArrayList<>();
        List<ExamAttemptQuestion> attemptQuestions = examAttemptQuestionRepository != null
                ? examAttemptQuestionRepository.findByAttemptIdOrderByQuestionOrderAsc(attempt.getId())
                : List.of();
        if (attemptQuestions != null && !attemptQuestions.isEmpty()) {
            for (ExamAttemptQuestion eq : attemptQuestions) {
                if (eq.getQuestion() != null)
                    questions.add(eq.getQuestion());
            }
        } else if (questionRepository != null) {
            questions = questionRepository.findByExamId(attempt.getExam().getId());
            if (questions.isEmpty() && attempt.getExam().getStack() != null) {
                questions = questionRepository.findByStackIgnoreCase(attempt.getExam().getStack());
            }
            if (questions.isEmpty()) {
                questions = questionRepository.findByIsActiveTrue();
            }
        }
        if (questions.isEmpty())
            return 0;

        double correctMarksSum = 0;
        for (Question q : questions) {
            String correct = q.getCorrectOption() != null ? q.getCorrectOption().trim() : "";

            String userSelected = resolveSelectedOption(q.getId(), aaList, aList);

            if (userSelected != null && !correct.isEmpty() && correct.equalsIgnoreCase(userSelected)) {
                correctMarksSum += attempt.getExam().getQuestionMarks(q.getDifficulty(), questions);
            }
        }
        int finalScore = (int) Math.round(correctMarksSum);
        Integer totMarksVal = attempt.getExam().getTotalMarks() != null ? attempt.getExam().getTotalMarks() : 100;
        return Math.min(finalScore, totMarksVal);
    }

    private int calculateOffsetSeconds(LocalDateTime eventTime, UUID attemptId) {
        if (eventTime == null)
            return 0;

        List<RecordingSession> sessions = recordingSessionRepository.findByAttemptId(attemptId);
        LocalDateTime startedAt = null;
        if (sessions != null && !sessions.isEmpty()) {
            sessions.sort((a, b) -> {
                if (a.getStartedAt() == null)
                    return 1;
                if (b.getStartedAt() == null)
                    return -1;
                return a.getStartedAt().compareTo(b.getStartedAt());
            });
            startedAt = sessions.get(0).getStartedAt();
        }

        if (startedAt == null) {
            ExamAttempt attempt = attemptRepository.findById(attemptId).orElse(null);
            if (attempt != null) {
                startedAt = attempt.getStartTime();
            }
        }

        if (startedAt != null) {
            long seconds = java.time.Duration.between(startedAt, eventTime).toSeconds();
            return seconds >= 0 ? (int) seconds : 0;
        }

        return 0;
    }

    private String getReadableDescription(String type) {
        if (type == null)
            return "Integrity Warning";
        switch (type.toUpperCase()) {
            case "WINDOW_BLUR":
                return "Window Focus Lost (Tab Switched / Minimised)";
            case "WINDOW_RESIZE":
                return "Browser Window Resized";
            case "TAB_SWITCH":
                return "Tab Switched";
            case "FULLSCREEN_EXIT":
                return "Fullscreen Mode Exited";
            case "MULTIPLE_FACES":
            case "MULTIPLE_FACE":
                return "Multiple Faces Detected";
            case "FACE_NOT_DETECTED":
                return "Candidate Not Visible / Out of Camera";
            case "FACE_NOT_DETECTED_TIMEOUT":
                return "No face/candidate detected for 60 seconds.";
            case "GAZE_AWAY":
                return "Candidate Gaze Away from Screen";
            case "SECOND_DEVICE":
            case "MOBILE_PHONE":
                return "Mobile Phone / Second Device Detected";
            case "MOBILE_PHONE_TIMEOUT":
                return "Mobile phone/second device continuously detected for 60 seconds.";
            case "VOICE_DETECTED":
                return "Voice Detected";
            default:
                return type.replace("_", " ");
        }
    }

    private boolean isValidVideoUrl(String url) {
        if (url == null) return false;
        String trimmed = url.trim();
        return !trimmed.isEmpty()
                && !"null".equalsIgnoreCase(trimmed)
                && !"undefined".equalsIgnoreCase(trimmed);
    }

    private String findLocalFallbackRecordingUrl(UUID attemptId) {
        if (attemptId == null) return "";
        String prefix = attemptId.toString();
        String uploadBase = (localUploadDir != null && !localUploadDir.isBlank()) ? localUploadDir.trim() : "uploads";
        for (String dirPath : List.of(uploadBase + "/recordings", "uploads/recordings")) {
            try {
                java.io.File dir = new java.io.File(dirPath);
                if (dir.exists() && dir.isDirectory()) {
                    java.io.File[] matches = dir.listFiles((d, name) -> name != null && name.startsWith(prefix));
                    if (matches != null && matches.length > 0) {
                        Arrays.sort(matches, Comparator.comparingLong(java.io.File::lastModified).reversed());
                        return "/api/media/uploads/recordings/" + matches[0].getName();
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    /**
     * Rewrite internal/MinIO/local/expired-presigned media URLs (recordings, snapshots, integrity violations)
     * to the backend's /api/media/ proxy path while preserving bucket path prefixes.
     */
    String normalizeMediaUrl(String url) {
        if (!isValidVideoUrl(url)) {
            return "";
        }
        String trimmed = url.trim();
        boolean isPresigned = trimmed.contains("X-Amz-") || trimmed.contains("AWSAccessKeyId=");
        int qIdx = trimmed.indexOf('?');
        String cleanUrl = qIdx != -1 ? trimmed.substring(0, qIdx) : trimmed;

        if (cleanUrl.contains(":9000/")) {
            String sub = cleanUrl.substring(cleanUrl.indexOf(":9000/") + 6);
            while (sub.startsWith("/")) {
                sub = sub.substring(1);
            }
            return "/api/media/" + sub;
        }
        if (cleanUrl.contains("/api/media/")) {
            return cleanUrl.substring(cleanUrl.indexOf("/api/media/"));
        }
        if (cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
            boolean isAwsPublic = cleanUrl.startsWith("https://") && cleanUrl.contains("amazonaws.com") && !isPresigned;
            if (isAwsPublic) {
                return trimmed;
            }
            try {
                java.net.URI uri = java.net.URI.create(cleanUrl);
                String path = uri.getPath();
                if (path != null && !path.isBlank()) {
                    for (String folder : new String[] { "/recordings/", "/snapshots/", "/integrity-violations/" }) {
                        if (path.contains(folder)) {
                            while (path.startsWith("/")) {
                                path = path.substring(1);
                            }
                            return "/api/media/" + path;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (cleanUrl.startsWith("/uploads/")) {
            return "/api/media" + cleanUrl;
        }
        if (cleanUrl.startsWith("uploads/")) {
            return "/api/media/" + cleanUrl;
        }
        for (String folder : new String[] { "/recordings/", "/snapshots/", "/integrity-violations/" }) {
            int idx = cleanUrl.indexOf(folder);
            if (idx != -1) {
                return "/api/media/" + cleanUrl.substring(idx + 1);
            }
        }
        if (cleanUrl.startsWith("recordings/") || cleanUrl.startsWith("snapshots/") || cleanUrl.startsWith("integrity-violations/")) {
            return "/api/media/" + cleanUrl;
        }
        return trimmed;
    }
}
