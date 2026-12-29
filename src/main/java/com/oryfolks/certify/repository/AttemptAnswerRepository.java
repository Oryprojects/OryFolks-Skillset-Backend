package com.oryfolks.certify.repository;

import com.oryfolks.certify.entity.AttemptAnswer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface AttemptAnswerRepository extends JpaRepository<AttemptAnswer, UUID> {

    @Query("SELECT aa FROM AttemptAnswer aa JOIN FETCH aa.question WHERE aa.attempt.id = :attemptId")
    List<AttemptAnswer> findByAttemptId(@Param("attemptId") UUID attemptId);

    void deleteByAttemptId(UUID attemptId);

    long countByAttemptId(UUID attemptId);

    @Modifying
    @Transactional
    @Query("DELETE FROM AttemptAnswer aa WHERE aa.question.id = :questionId")
    void deleteByQuestionId(@Param("questionId") UUID questionId);

    @Modifying
    @Transactional
    @Query("DELETE FROM AttemptAnswer aa WHERE aa.question.id IN :questionIds")
    void deleteByQuestionIdIn(@Param("questionIds") Collection<UUID> questionIds);

}