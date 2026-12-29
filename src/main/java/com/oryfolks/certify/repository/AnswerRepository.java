package com.oryfolks.certify.repository;

import com.oryfolks.certify.entity.Answer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AnswerRepository extends JpaRepository<Answer, UUID> {
    List<Answer> findByAttemptId(UUID attemptId);
    Optional<Answer> findByAttemptIdAndQuestionId(UUID attemptId, UUID questionId);
    void deleteByAttemptId(UUID attemptId);
    boolean existsByQuestionId(UUID questionId);

    @Modifying
    @Transactional
    @Query("DELETE FROM Answer a WHERE a.question.id = :questionId")
    void deleteByQuestionId(@Param("questionId") UUID questionId);

    @Modifying
    @Transactional
    @Query("DELETE FROM Answer a WHERE a.question.id IN :questionIds")
    void deleteByQuestionIdIn(@Param("questionIds") Collection<UUID> questionIds);
}
