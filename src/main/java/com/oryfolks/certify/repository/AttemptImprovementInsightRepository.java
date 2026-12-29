package com.oryfolks.certify.repository;

import com.oryfolks.certify.entity.AttemptImprovementInsight;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface AttemptImprovementInsightRepository extends JpaRepository<AttemptImprovementInsight, UUID> {
    Optional<AttemptImprovementInsight> findByAttemptId(UUID attemptId);
    void deleteByAttemptId(UUID attemptId);
}
