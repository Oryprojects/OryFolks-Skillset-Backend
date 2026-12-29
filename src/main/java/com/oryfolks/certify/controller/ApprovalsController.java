package com.oryfolks.certify.controller;

import com.oryfolks.certify.entity.*;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.repository.*;
import com.oryfolks.certify.response.ApiResponse;
import com.oryfolks.certify.service.ExamPoolStatusService;
import com.oryfolks.certify.util.ExamPoolEvaluator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.LocalDateTime;
import java.util.*;

@RestController
@RequestMapping("/api/admin/approvals")
public class ApprovalsController {

    @Autowired
    private ApprovalRequestRepository approvalRepository;

    @Autowired
    private ExamRepository examRepository;

    @Autowired
    private QuestionRepository questionRepository;

    @Autowired
    private GovernanceSettingRepository governanceSettingRepository;

    @Autowired
    private AccessAuditLogRepository auditLogRepository;

    @Autowired
    private com.oryfolks.certify.util.AdminUserHelper adminUserHelper;

    @Autowired
    private ExamAttemptRepository attemptRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired(required = false)
    private ExamPoolStatusService examPoolStatusService;

    @GetMapping("/pending")
    public ResponseEntity<ApiResponse<List<ApprovalRequest>>> getPendingApprovals() {
        List<ApprovalRequest> pending = approvalRepository.findByStatusOrderByRequestedAtDesc("PENDING");
        return ResponseEntity.ok(ApiResponse.success("Pending approvals retrieved", pending));
    }

    @PostMapping("/{id}/approve")
    @Transactional
    public ResponseEntity<ApiResponse<ApprovalRequest>> approve(
            @PathVariable String id,
            @RequestBody(required = false) Map<String, String> body,
            Principal principal) {

        ApprovalRequest req = approvalRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Approval request not found: " + id));

        String note = body != null ? body.getOrDefault("note", "") : "";
        String adminName = adminUserHelper.resolveAdminName(principal);

        req.setStatus("APPROVED");
        req.setResolvedBy(adminName);
        req.setResolvedAt(LocalDateTime.now());
        req.setResolutionNote(note);

        // Execute side effect based on approval type
        if ("EXAM_ACTIVATE".equalsIgnoreCase(req.getType()) || "EXAM_DEACTIVATE".equalsIgnoreCase(req.getType())) {
            UUID examId = UUID.fromString(req.getTargetId());
            Exam exam = examRepository.findById(examId).orElse(null);
            if (exam != null) {
                if ("EXAM_ACTIVATE".equalsIgnoreCase(req.getType())) {
                    ExamPoolEvaluator.PoolEligibility eligibility = examPoolStatusService != null
                            ? examPoolStatusService.evaluateExam(exam)
                            : ExamPoolEvaluator.evaluate(exam, questionRepository != null
                                    ? questionRepository.findByExamId(examId)
                                    : List.of());
                    if (!eligibility.eligible()) {
                        throw new RuntimeException(eligibility.ineligibilityReason());
                    }
                }

                ExamStatus newStatus = "EXAM_ACTIVATE".equalsIgnoreCase(req.getType()) ? ExamStatus.ACTIVE : ExamStatus.INACTIVE;
                auditLogRepository.save(AccessAuditLog.builder()
                        .userName(adminName)
                        .action(req.getType())
                        .module("Exams Library")
                        .oldValue(exam.getStatus().name())
                        .newValue(newStatus.name())
                        .build());

                exam.setStatus(newStatus);
                examRepository.save(exam);
            }
        } else if ("RETENTION_CHANGE".equalsIgnoreCase(req.getType())) {
            List<GovernanceSetting> settings = governanceSettingRepository.findAll();
            if (!settings.isEmpty() && req.getPayloadJson() != null) {
                try {
                    String[] parts = req.getPayloadJson().split(":");
                    int newDays = Integer.parseInt(parts[0]);
                    GovernanceSetting gs = settings.get(0);
                    auditLogRepository.save(AccessAuditLog.builder()
                            .userName(adminName)
                            .action("RETENTION_POLICY_CHANGE")
                            .module("Governance")
                            .oldValue(gs.getRetentionDays() + "d")
                            .newValue(newDays + "d")
                            .build());

                    gs.setRetentionDays(newDays);
                    governanceSettingRepository.save(gs);
                } catch (Exception ignored) {}
            }
        } else if ("CANDIDATE_UNLOCK".equalsIgnoreCase(req.getType())) {
            try {
                String[] parts = req.getTargetId().split(":");
                UUID candidateId = UUID.fromString(parts[0]);
                UUID examId = parts.length > 1 ? UUID.fromString(parts[1]) : null;

                User candidate = userRepository.findById(candidateId).orElse(null);
                if (candidate != null) {
                    List<ExamAttempt> candidateAttempts = attemptRepository.findByCandidateIdOrderByCreatedAtDesc(candidate.getId());
                    if (examId != null) {
                        for (ExamAttempt a : candidateAttempts) {
                            if (a.getExam() != null && examId.equals(a.getExam().getId())) {
                                a.setRetryOverrideApproved(true);
                                attemptRepository.save(a);
                            }
                        }
                    } else {
                        for (ExamAttempt a : candidateAttempts) {
                            a.setRetryOverrideApproved(true);
                            attemptRepository.save(a);
                        }
                    }
                }
                String candName = candidate != null ? candidate.getFullName() : parts[0];
                auditLogRepository.save(AccessAuditLog.builder()
                        .userName(adminName)
                        .action("Approved 30-day exam retry override lock for candidate: " + candName)
                        .module("Candidates")
                        .oldValue("LOCKED")
                        .newValue("UNLOCKED")
                        .build());
            } catch (Exception ignored) {}
        }

        ApprovalRequest saved = approvalRepository.save(req);
        return ResponseEntity.ok(ApiResponse.success("Request approved", saved));
    }

    @PostMapping("/{id}/reject")
    @Transactional
    public ResponseEntity<ApiResponse<ApprovalRequest>> reject(
            @PathVariable String id,
            @RequestBody(required = false) Map<String, String> body,
            Principal principal) {

        ApprovalRequest req = approvalRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Approval request not found: " + id));

        String note = body != null ? body.getOrDefault("note", "") : "";
        String adminName = adminUserHelper.resolveAdminName(principal);

        req.setStatus("REJECTED");
        req.setResolvedBy(adminName);
        req.setResolvedAt(LocalDateTime.now());
        req.setResolutionNote(note);

        // Execute audit log for rejection based on approval type
        if ("EXAM_ACTIVATE".equalsIgnoreCase(req.getType()) || "EXAM_DEACTIVATE".equalsIgnoreCase(req.getType())) {
            UUID examId = null;
            try {
                examId = UUID.fromString(req.getTargetId());
            } catch (Exception ignored) {}
            Exam exam = examId != null ? examRepository.findById(examId).orElse(null) : null;
            auditLogRepository.save(AccessAuditLog.builder()
                    .userName(adminName)
                    .action("REJECT_" + req.getType())
                    .module("Exams Library")
                    .oldValue(exam != null && exam.getStatus() != null ? exam.getStatus().name() : "PENDING")
                    .newValue("REJECTED")
                    .build());
        } else if ("RETENTION_CHANGE".equalsIgnoreCase(req.getType())) {
            String requestedDays = "180d";
            if (req.getPayloadJson() != null && req.getPayloadJson().contains(":")) {
                requestedDays = req.getPayloadJson().split(":")[0] + "d";
            }
            auditLogRepository.save(AccessAuditLog.builder()
                    .userName(adminName)
                    .action("REJECT_RETENTION_POLICY_CHANGE")
                    .module("Governance")
                    .oldValue(requestedDays)
                    .newValue("REJECTED")
                    .build());
        } else if ("CANDIDATE_UNLOCK".equalsIgnoreCase(req.getType())) {
            String candName = req.getTargetId();
            try {
                String[] parts = req.getTargetId().split(":");
                UUID candidateId = UUID.fromString(parts[0]);
                User candidate = userRepository.findById(candidateId).orElse(null);
                if (candidate != null) {
                    candName = candidate.getFullName() != null && !candidate.getFullName().isBlank() ? candidate.getFullName() : candidate.getUsername();
                }
            } catch (Exception ignored) {}
            auditLogRepository.save(AccessAuditLog.builder()
                    .userName(adminName)
                    .action("Rejected 30-day exam retry override lock for candidate: " + candName)
                    .module("Candidates")
                    .oldValue("LOCKED")
                    .newValue("REJECTED")
                    .build());
        } else {
            auditLogRepository.save(AccessAuditLog.builder()
                    .userName(adminName)
                    .action("REJECT_" + (req.getType() != null ? req.getType() : "REQUEST"))
                    .module("Governance")
                    .oldValue("PENDING")
                    .newValue("REJECTED")
                    .build());
        }

        ApprovalRequest saved = approvalRepository.save(req);
        return ResponseEntity.ok(ApiResponse.success("Request rejected", saved));
    }
}
