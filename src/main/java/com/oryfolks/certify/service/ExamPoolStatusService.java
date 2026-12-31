package com.oryfolks.certify.service;

import com.oryfolks.certify.entity.AccessAuditLog;
import com.oryfolks.certify.entity.Exam;
import com.oryfolks.certify.entity.Question;
import com.oryfolks.certify.enums.ExamStatus;
import com.oryfolks.certify.repository.AccessAuditLogRepository;
import com.oryfolks.certify.repository.ExamRepository;
import com.oryfolks.certify.repository.QuestionRepository;
import com.oryfolks.certify.util.ExamPoolEvaluator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Evaluates exam pool and per-difficulty active question eligibility, and automatically
 * moves ACTIVE exams to INACTIVE whenever pool/difficulty requirements are violated.
 */
@Service
public class ExamPoolStatusService {

    @Autowired
    private ExamRepository examRepository;

    @Autowired
    private QuestionRepository questionRepository;

    @Autowired(required = false)
    private AccessAuditLogRepository auditLogRepository;

    public List<Question> loadExamQuestions(UUID examId) {
        if (examId == null || questionRepository == null) {
            return List.of();
        }
        List<Question> allForExam = questionRepository.findByExamId(examId);
        if (allForExam != null && !allForExam.isEmpty()) {
            return allForExam;
        }
        List<Question> activeForExam = questionRepository.findByExamIdAndIsActiveTrue(examId);
        return activeForExam != null ? activeForExam : List.of();
    }

    public ExamPoolEvaluator.PoolEligibility evaluateExam(Exam exam) {
        if (exam == null) {
            return ExamPoolEvaluator.evaluate(null, List.of());
        }
        return ExamPoolEvaluator.evaluate(exam, loadExamQuestions(exam.getId()));
    }

    @Transactional
    public boolean syncPoolSizeWithAvailableQuestions(Exam exam) {
        if (exam == null) {
            return false;
        }
        List<Question> questions = loadExamQuestions(exam.getId());
        long activeTotal = 0;
        for (Question q : questions) {
            if (ExamPoolEvaluator.isQuestionActive(q)) {
                activeTotal++;
            }
        }
        int currentPoolSize = exam.getQuestionPool() != null
                ? exam.getQuestionPool()
                : (exam.getQuestionPoolSize() != null ? exam.getQuestionPoolSize() : 0);
        if (activeTotal > currentPoolSize) {
            exam.setQuestionPool((int) activeTotal);
            if (examRepository != null) {
                examRepository.save(exam);
            }
            return true;
        }
        return false;
    }

    @Transactional
    public boolean deactivateIfIneligible(Exam exam, String actorName) {
        if (exam == null || exam.getStatus() != ExamStatus.ACTIVE) {
            return false;
        }
        ExamPoolEvaluator.PoolEligibility eligibility = evaluateExam(exam);
        if (eligibility.eligible()) {
            return false;
        }

        exam.setStatus(ExamStatus.INACTIVE);
        if (examRepository != null) {
            examRepository.save(exam);
        }

        if (auditLogRepository != null) {
            try {
                auditLogRepository.save(AccessAuditLog.builder()
                        .userName(actorName != null && !actorName.isBlank() ? actorName : "System")
                        .action("AUTO_DEACTIVATE_EXAM")
                        .module("Exams Library")
                        .oldValue("ACTIVE")
                        .newValue("INACTIVE")
                        .build());
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    @Transactional
    public List<String> syncExamsAfterQuestionChange(Collection<UUID> examIds, String actorName) {
        List<String> deactivatedTitles = new ArrayList<>();
        if (examIds == null || examIds.isEmpty() || examRepository == null) {
            return deactivatedTitles;
        }

        Set<UUID> uniqueIds = new LinkedHashSet<>();
        for (UUID id : examIds) {
            if (id != null) {
                uniqueIds.add(id);
            }
        }

        for (UUID examId : uniqueIds) {
            Exam exam = examRepository.findById(examId).orElse(null);
            syncPoolSizeWithAvailableQuestions(exam);
            if (deactivateIfIneligible(exam, actorName)) {
                deactivatedTitles.add(exam.getTitle() != null ? exam.getTitle() : examId.toString());
            }
        }
        return deactivatedTitles;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void reconcileActiveExamsOnStartup() {
        if (examRepository == null) {
            return;
        }
        try {
            List<Exam> allExams = examRepository.findAll();
            if (allExams != null) {
                for (Exam exam : allExams) {
                    syncPoolSizeWithAvailableQuestions(exam);
                    if (exam.getStatus() == ExamStatus.ACTIVE) {
                        deactivateIfIneligible(exam, "System");
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }
}

