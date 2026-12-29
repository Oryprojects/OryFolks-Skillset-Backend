package com.oryfolks.certify.repository;

import com.oryfolks.certify.entity.RecordingSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface RecordingSessionRepository extends JpaRepository<RecordingSession, UUID> {
    // attempt is a @ManyToOne field — use findByAttempt_Id to traverse the relationship
    List<RecordingSession> findByAttempt_Id(UUID attemptId);
    void deleteByAttempt_Id(UUID attemptId);

    // Convenience aliases so callers don't need to change
    default List<RecordingSession> findByAttemptId(UUID attemptId) {
        return findByAttempt_Id(attemptId);
    }
    default void deleteByAttemptId(UUID attemptId) {
        deleteByAttempt_Id(attemptId);
    }
}
