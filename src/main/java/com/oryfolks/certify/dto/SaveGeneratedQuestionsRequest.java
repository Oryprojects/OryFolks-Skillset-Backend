package com.oryfolks.certify.dto;

import lombok.*;

import java.util.List;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SaveGeneratedQuestionsRequest {
    @Setter(AccessLevel.NONE)
    private UUID examId;
    private List<GeneratedQuestionDTO> questions;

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
