package com.oryfolks.certify.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ImprovementInsightsResponseDTO {

    private UUID attemptId;
    private boolean available;
    private String reason; // PENDING_APPROVAL | REJECTED | TERMINATED | NO_QUESTIONS
    private String examTitle;
    private int totalQuestions;
    private int totalCorrect;
    private int overallScorePercent;
    private String overallSummary;
    private boolean aiGenerated;
    private String aiModel;
    private LocalDateTime generatedAt;
    private Integer reportVersion;
    private int uncategorizedQuestions;

    @Builder.Default
    private List<TopicPerformance> topics = new ArrayList<>();

    @Builder.Default
    private List<SectionPerformance> sections = new ArrayList<>();

    @Builder.Default
    private List<Recommendation> recommendations = new ArrayList<>();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TopicPerformance {
        private String topic;
        private int totalQuestions;
        private int correct;
        private int incorrect;
        private int unanswered;
        private int scorePercent; // marks-weighted (rounded)
        private double accuracyPercent; // correct / total (1 decimal)
        private String status; // STRONG | DEVELOPING | NEEDS_PRACTICE | PRIORITY
        private String priority; // HIGH | MEDIUM | LOW | NONE
        private String confidence; // SUFFICIENT | PRELIMINARY | INSUFFICIENT
        private String message;

        @Builder.Default
        private List<DifficultyBreakdown> difficulty = new ArrayList<>();

        private String aiReason;

        @Builder.Default
        private List<String> focusConcepts = new ArrayList<>();

        private String nextStep;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DifficultyBreakdown {
        private String level; // EASY | MEDIUM | HARD
        private int total;
        private int correct;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SectionPerformance {
        private String name;
        private int totalQuestions;
        private int correct;
        private int scorePercent;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Recommendation {
        private int rank;
        private String topic;
        private String priority; // HIGH | MEDIUM | LOW | NONE
        private String title;
        private String action;
        private String reason;

        @Builder.Default
        private List<String> focusConcepts = new ArrayList<>();

        private int practiceQuestions;
    }
}
