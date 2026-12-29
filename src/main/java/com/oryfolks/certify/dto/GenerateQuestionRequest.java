package com.oryfolks.certify.dto;

import lombok.*;

import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class GenerateQuestionRequest {
    private String stack;          // Java, React, Python, Node, SQL
    private String level;          // L1, L2, L3, L4, L5
    private String difficulty;     // EASY, MEDIUM, HARD
    private String type;           // MCQ, CODING, DESCRIPTIVE
    private String topic;          // Prompt / specific topic guidelines
    @Builder.Default
    private Integer count = 10;     // Default 10 questions (5 Easy + 3 Medium + 2 Hard when difficulty=null)
    @Setter(AccessLevel.NONE)
    private UUID examId;           // Optional exam ID
    private String difficultyMode; // MANUAL or SINGLE
    private Integer beginnerPct;
    private Integer intermediatePct;
    private Integer advancedPct;

    public void setExamId(Object id) {
        if (id == null) {
            this.examId = null;
        } else if (id instanceof UUID) {
            this.examId = (UUID) id;
        } else {
            try {
                this.examId = UUID.fromString(id.toString().trim());
            } catch (Exception ignored) {
                this.examId = null;
            }
        }
    }
}
