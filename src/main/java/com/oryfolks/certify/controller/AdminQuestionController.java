package com.oryfolks.certify.controller;

import com.oryfolks.certify.dto.GenerateQuestionRequest;
import com.oryfolks.certify.dto.GeneratedQuestionDTO;
import com.oryfolks.certify.dto.SaveGeneratedQuestionsRequest;
import com.oryfolks.certify.entity.AccessAuditLog;
import com.oryfolks.certify.entity.Exam;
import com.oryfolks.certify.entity.Question;
import com.oryfolks.certify.repository.AccessAuditLogRepository;
import com.oryfolks.certify.repository.ExamRepository;
import com.oryfolks.certify.repository.QuestionRepository;
import com.oryfolks.certify.repository.ExamAttemptQuestionRepository;
import com.oryfolks.certify.repository.AttemptAnswerRepository;
import com.oryfolks.certify.repository.AnswerRepository;
import com.oryfolks.certify.response.ApiResponse;
import com.oryfolks.certify.service.ExamPoolStatusService;
import com.oryfolks.certify.service.impl.GeminiService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

@RestController
@RequestMapping("/api/admin/questions")
public class AdminQuestionController {

    @Autowired
    private QuestionRepository questionRepository;

    @Autowired
    private ExamRepository examRepository;

    @Autowired
    private AccessAuditLogRepository auditLogRepository;

    @Autowired
    private com.oryfolks.certify.util.AdminUserHelper adminUserHelper;

    @Autowired
    private GeminiService geminiService;

    @Autowired
    private ExamAttemptQuestionRepository examAttemptQuestionRepository;

    @Autowired
    private AttemptAnswerRepository attemptAnswerRepository;

    @Autowired
    private AnswerRepository answerRepository;

    @Autowired(required = false)
    private ExamPoolStatusService examPoolStatusService;

    @GetMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> getQuestions(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String stack,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String level,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID examId) {

        List<Question> questions;
        try {
            questions = questionRepository.findAllByOrderByCreatedAtDesc();
        } catch (Exception e) {
            try {
                questions = questionRepository.findAll();
            } catch (Exception ex) {
                questions = new ArrayList<>();
            }
        }

        if (examId != null) {
            questions = questions.stream().filter(item ->
                    item.getExam() != null && examId.equals(item.getExam().getId())
            ).toList();
        }

        if (q != null && !q.isBlank()) {
            String query = q.toLowerCase();
            questions = questions.stream().filter(item ->
                    (item.getQuestionText() != null && item.getQuestionText().toLowerCase().contains(query)) ||
                    (item.getTopic() != null && item.getTopic().toLowerCase().contains(query))
            ).toList();
        }
        if (stack != null && !stack.isBlank()) {
            questions = questions.stream().filter(item -> item.getStack() != null && item.getStack().equalsIgnoreCase(stack)).toList();
        }
        if (type != null && !type.isBlank()) {
            questions = questions.stream().filter(item -> item.getType() != null && item.getType().equalsIgnoreCase(type)).toList();
        }
        if (level != null && !level.isBlank()) {
            questions = questions.stream().filter(item -> item.getLevel() != null && item.getLevel().equalsIgnoreCase(level)).toList();
        }
        if (status != null && !status.isBlank()) {
            questions = questions.stream().filter(item ->
                (item.getStatus() != null && item.getStatus().equalsIgnoreCase(status)) ||
                (status.equalsIgnoreCase("ACTIVE") && Boolean.TRUE.equals(item.getIsActive()))
            ).toList();
        }

        Map<String, Object> result = new HashMap<>();
        result.put("rows", questions);
        result.put("total", questions.size());
        return ResponseEntity.ok(ApiResponse.success("Questions retrieved", result));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<Question>> getQuestion(@PathVariable UUID id) {
        Question question = questionRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Question not found: " + id));
        return ResponseEntity.ok(ApiResponse.success("Question retrieved", question));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<Question>> createQuestion(@RequestBody Question question, Principal principal) {
        if (question.getStatus() == null || question.getStatus().isBlank()) question.setStatus("ACTIVE");
        question.setIsActive("ACTIVE".equalsIgnoreCase(question.getStatus()));
        if (question.getSource() == null || question.getSource().isBlank()) question.setSource("MANUAL");
        if (question.getType() == null || question.getType().isBlank()) question.setType("MCQ");
        if (question.getDifficulty() == null || question.getDifficulty().isBlank()) question.setDifficulty("EASY");
        if (question.getTopic() == null || question.getTopic().isBlank()) question.setTopic("General");

        if (question.getMarks() == null || question.getMarks() < 1) {
            String diff = question.getDifficulty();
            int defaultMarks = "HARD".equalsIgnoreCase(diff) ? 3 : ("MEDIUM".equalsIgnoreCase(diff) ? 2 : 1);
            question.setMarks(defaultMarks);
        }

        if (question.getLevel() == null || question.getLevel().isBlank()) {
            String diff = question.getDifficulty();
            String defaultLevel = "HARD".equalsIgnoreCase(diff) ? "L3" : ("MEDIUM".equalsIgnoreCase(diff) ? "L2" : "L1");
            question.setLevel(defaultLevel);
        }

        UUID targetExamId = null;
        if (question.getAssignedExamId() != null) {
            targetExamId = question.getAssignedExamId();
        } else if (question.retrieveExamId() != null) {
            targetExamId = question.retrieveExamId();
        } else if (question.getExam() != null && question.getExam().getId() != null) {
            targetExamId = question.getExam().getId();
        }

        if (targetExamId != null) {
            Exam exam = examRepository.findById(targetExamId).orElse(null);
            question.setExam(exam);
            if (exam != null && (question.getStack() == null || question.getStack().isBlank())) {
                question.setStack(exam.getStack());
            }
        } else {
            List<Exam> allExams = examRepository.findAll();
            if (!allExams.isEmpty()) {
                question.setExam(allExams.get(0));
            }
        }

        Question saved = questionRepository.save(question);
        if (saved.getExam() != null && saved.getExam().getId() != null) {
            syncAffectedExams(List.of(saved.getExam().getId()), adminUserHelper.resolveAdminName(principal));
        }

        auditLogRepository.save(AccessAuditLog.builder()
                .userName(adminUserHelper.resolveAdminName(principal))
                .action("CREATE_QUESTION")
                .module("Question Bank")
                .oldValue("-")
                .newValue(saved.getId().toString())
                .build());

        return ResponseEntity.ok(ApiResponse.success("Question created", saved));
    }

    @PutMapping("/{id}")
    @Transactional
    public ResponseEntity<ApiResponse<Question>> updateQuestion(
            @PathVariable UUID id,
            @RequestBody Question payload,
            Principal principal) {

        Question existing = questionRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Question not found: " + id));
        UUID previousExamId = existing.getExam() != null ? existing.getExam().getId() : null;

        UUID targetExamId = null;
        if (payload.getAssignedExamId() != null) {
            targetExamId = payload.getAssignedExamId();
        } else if (payload.retrieveExamId() != null) {
            targetExamId = payload.retrieveExamId();
        } else if (payload.getExam() != null && payload.getExam().getId() != null) {
            targetExamId = payload.getExam().getId();
        }

        if (targetExamId != null) {
            Exam exam = examRepository.findById(targetExamId).orElse(null);
            if (exam != null) {
                existing.setExam(exam);
                if (payload.getStack() == null || payload.getStack().isBlank()) {
                    existing.setStack(exam.getStack());
                }
            }
        }
        if (payload.getQuestionText() != null) existing.setQuestionText(payload.getQuestionText());
        if (payload.getStack() != null) existing.setStack(payload.getStack());
        if (payload.getTopic() != null) existing.setTopic(payload.getTopic());
        if (payload.getType() != null) existing.setType(payload.getType());
        if (payload.getLevel() != null) existing.setLevel(payload.getLevel());
        if (payload.getDifficulty() != null) existing.setDifficulty(payload.getDifficulty());
        if (payload.getMarks() != null) existing.setMarks(payload.getMarks());
        if (payload.getStatus() != null) {
            existing.setStatus(payload.getStatus());
            existing.setIsActive("ACTIVE".equalsIgnoreCase(payload.getStatus()));
        }
        if (payload.getIsActive() != null) {
            existing.setIsActive(payload.getIsActive());
            existing.setStatus(Boolean.TRUE.equals(payload.getIsActive()) ? "ACTIVE" : "INACTIVE");
        }
        if (payload.getOptionA() != null) existing.setOptionA(payload.getOptionA());
        if (payload.getOptionB() != null) existing.setOptionB(payload.getOptionB());
        if (payload.getOptionC() != null) existing.setOptionC(payload.getOptionC());
        if (payload.getOptionD() != null) existing.setOptionD(payload.getOptionD());
        if (payload.getCorrectOption() != null) existing.setCorrectOption(payload.getCorrectOption());
        if (payload.getCodeSnippet() != null) existing.setCodeSnippet(payload.getCodeSnippet());
        if (payload.getLanguage() != null) existing.setLanguage(payload.getLanguage());

        Question saved = questionRepository.save(existing);
        questionRepository.flush();

        List<UUID> affectedExamIds = new ArrayList<>();
        if (previousExamId != null) affectedExamIds.add(previousExamId);
        if (saved.getExam() != null && saved.getExam().getId() != null) affectedExamIds.add(saved.getExam().getId());
        syncAffectedExams(affectedExamIds, adminUserHelper.resolveAdminName(principal));

        auditLogRepository.save(AccessAuditLog.builder()
                .userName(adminUserHelper.resolveAdminName(principal))
                .action("EDIT_QUESTION")
                .module("Question Bank")
                .oldValue("-")
                .newValue(saved.getId().toString())
                .build());

        return ResponseEntity.ok(ApiResponse.success("Question updated", saved));
    }

    @DeleteMapping("/{id}")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Boolean>>> deleteQuestion(@PathVariable UUID id, Principal principal) {
        Question q = questionRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Question not found: " + id));
        UUID affectedExamId = q.getExam() != null ? q.getExam().getId() : null;

        try {
            if (examAttemptQuestionRepository != null) {
                examAttemptQuestionRepository.deleteByQuestionId(id);
            }
        } catch (Exception ignored) {}
        try {
            if (attemptAnswerRepository != null) {
                attemptAnswerRepository.deleteByQuestionId(id);
            }
        } catch (Exception ignored) {}
        try {
            if (answerRepository != null) {
                answerRepository.deleteByQuestionId(id);
            }
        } catch (Exception ignored) {}

        questionRepository.delete(q);
        questionRepository.flush();
        if (affectedExamId != null) {
            syncAffectedExams(List.of(affectedExamId), adminUserHelper.resolveAdminName(principal));
        }

        auditLogRepository.save(AccessAuditLog.builder()
                .userName(adminUserHelper.resolveAdminName(principal))
                .action("DELETE_QUESTION")
                .module("Question Bank")
                .oldValue(id.toString())
                .newValue("PERMANENTLY_DELETED")
                .build());

        Map<String, Boolean> res = new HashMap<>();
        res.put("ok", true);
        return ResponseEntity.ok(ApiResponse.success("Question permanently deleted", res));
    }

    @PostMapping("/bulk-delete")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> bulkDelete(
            @RequestBody Map<String, Object> body,
            Principal principal) {

        List<String> idsStr = (List<String>) body.get("ids");
        int deletedCount = 0;
        List<UUID> affectedExamIds = new ArrayList<>();

        if (idsStr != null && !idsStr.isEmpty()) {
            List<UUID> uuids = new ArrayList<>();
            for (String idStr : idsStr) {
                try {
                    uuids.add(UUID.fromString(idStr));
                } catch (Exception ignored) {}
            }

            if (!uuids.isEmpty()) {
                for (Question existingQ : questionRepository.findAllById(uuids)) {
                    if (existingQ != null && existingQ.getExam() != null && existingQ.getExam().getId() != null) {
                        affectedExamIds.add(existingQ.getExam().getId());
                    }
                }
                try {
                    if (examAttemptQuestionRepository != null) {
                        examAttemptQuestionRepository.deleteByQuestionIdIn(uuids);
                    }
                } catch (Exception ignored) {}
                try {
                    if (attemptAnswerRepository != null) {
                        attemptAnswerRepository.deleteByQuestionIdIn(uuids);
                    }
                } catch (Exception ignored) {}
                try {
                    if (answerRepository != null) {
                        answerRepository.deleteByQuestionIdIn(uuids);
                    }
                } catch (Exception ignored) {}

                try {
                    questionRepository.deleteByIdIn(uuids);
                    deletedCount = uuids.size();
                } catch (Exception ex) {
                    for (UUID id : uuids) {
                        try {
                            if (questionRepository.existsById(id)) {
                                questionRepository.deleteById(id);
                                deletedCount++;
                            }
                        } catch (Exception ignored) {}
                    }
                }
                questionRepository.flush();
            }
        }

        List<String> deactivatedExams = syncAffectedExams(affectedExamIds, adminUserHelper.resolveAdminName(principal));

        auditLogRepository.save(AccessAuditLog.builder()
                .userName(adminUserHelper.resolveAdminName(principal))
                .action("BULK_DELETE_QUESTIONS")
                .module("Question Bank")
                .oldValue(deletedCount + " items")
                .newValue("Permanently Deleted: " + deletedCount)
                .build());

        Map<String, Object> res = new HashMap<>();
        res.put("ok", true);
        res.put("deleted", deletedCount);
        res.put("deactivatedExams", deactivatedExams);
        return ResponseEntity.ok(ApiResponse.success("Bulk delete completed", res));
    }

    @RequestMapping(value = "/bulk", method = {RequestMethod.POST, RequestMethod.PUT})
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> bulkUpdate(
            @RequestBody Map<String, Object> body,
            Principal principal) {

        List<String> idsStr = (List<String>) body.get("ids");
        Map<String, Object> patch = (Map<String, Object>) body.get("patch");

        int updatedCount = 0;
        List<UUID> affectedExamIds = new ArrayList<>();
        if (idsStr != null && patch != null) {
            for (String idStr : idsStr) {
                try {
                    UUID id = UUID.fromString(idStr);
                    Optional<Question> opt = questionRepository.findById(id);
                    if (opt.isPresent()) {
                        Question q = opt.get();
                        if (q.getExam() != null && q.getExam().getId() != null) {
                            affectedExamIds.add(q.getExam().getId());
                        }
                        if (patch.containsKey("status")) {
                            String st = patch.get("status").toString();
                            q.setStatus(st);
                            q.setIsActive("ACTIVE".equalsIgnoreCase(st));
                        }
                        if (patch.containsKey("isActive")) {
                            boolean act = Boolean.parseBoolean(patch.get("isActive").toString());
                            q.setIsActive(act);
                            q.setStatus(act ? "ACTIVE" : "INACTIVE");
                        }
                        if (patch.containsKey("difficulty") && patch.get("difficulty") != null) {
                            q.setDifficulty(patch.get("difficulty").toString());
                        }
                        questionRepository.save(q);
                        updatedCount++;
                    }
                } catch (Exception ignored) {}
            }
            questionRepository.flush();
        }

        List<String> deactivatedExams = syncAffectedExams(affectedExamIds, adminUserHelper.resolveAdminName(principal));

        auditLogRepository.save(AccessAuditLog.builder()
                .userName(adminUserHelper.resolveAdminName(principal))
                .action("BULK_UPDATE_QUESTIONS")
                .module("Question Bank")
                .oldValue(updatedCount + " items")
                .newValue(patch != null ? patch.toString() : "-")
                .build());

        Map<String, Object> res = new HashMap<>();
        res.put("ok", true);
        res.put("updated", updatedCount);
        res.put("deactivatedExams", deactivatedExams);
        return ResponseEntity.ok(ApiResponse.success("Bulk update completed", res));
    }

    private List<String> syncAffectedExams(List<UUID> examIds, String actorName) {
        if (examPoolStatusService == null || examIds == null || examIds.isEmpty()) {
            return List.of();
        }
        return examPoolStatusService.syncExamsAfterQuestionChange(examIds, actorName);
    }
}
