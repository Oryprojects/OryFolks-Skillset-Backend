package com.oryfolks.certify.service;

import com.oryfolks.certify.controller.GeminiController;
import com.oryfolks.certify.dto.GeneratedQuestionDTO;
import com.oryfolks.certify.dto.SaveGeneratedQuestionsRequest;
import com.oryfolks.certify.entity.Exam;
import com.oryfolks.certify.entity.Question;
import com.oryfolks.certify.exception.BadRequestException;
import com.oryfolks.certify.repository.ExamRepository;
import com.oryfolks.certify.repository.QuestionRepository;
import com.oryfolks.certify.response.ApiResponse;
import com.oryfolks.certify.service.impl.GeminiService;
import com.oryfolks.certify.service.impl.QuestionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class QuestionServiceValidationTest {

    @Mock
    private QuestionRepository questionRepository;

    @Mock
    private ExamRepository examRepository;

    @Mock
    private GeminiService geminiService;

    @Mock
    private QuestionDuplicateDetectionService duplicateDetectionService;

    @InjectMocks
    private QuestionService questionService;

    private GeneratedQuestionDTO validMcq() {
        return GeneratedQuestionDTO.builder()
                .questionText("What is the time complexity of HashMap lookup?")
                .stack("Java")
                .type("MCQ")
                .level("L3")
                .difficulty("EASY")
                .marks(1)
                .optionA("O(1) average case")
                .optionB("O(log n)")
                .optionC("O(n)")
                .optionD("O(n log n)")
                .correctOption("A")
                .build();
    }

    @Test
    void saveGeneratedQuestions_rejectsEmptyQuestionTextAndOptions() {
        GeneratedQuestionDTO emptyDraft = GeneratedQuestionDTO.builder()
                .questionText("   ")
                .stack("Java")
                .type("MCQ")
                .optionA("")
                .optionB(null)
                .optionC(" ")
                .optionD("")
                .correctOption("A")
                .build();

        SaveGeneratedQuestionsRequest request = SaveGeneratedQuestionsRequest.builder()
                .examId(UUID.randomUUID())
                .questions(List.of(emptyDraft))
                .build();

        BadRequestException ex = assertThrows(
                BadRequestException.class,
                () -> questionService.saveGeneratedQuestions(request)
        );

        assertTrue(ex.getMessage().contains("Question 1"));
        assertTrue(ex.getMessage().contains("Question text"));
        assertTrue(ex.getMessage().contains("Option A"));
        assertTrue(ex.getMessage().contains("Option D"));
        verify(questionRepository, never()).saveAll(anyList());
    }

    @Test
    void saveGeneratedQuestions_rejectsBlankSingleOptionInMcq() {
        GeneratedQuestionDTO missingOptionC = validMcq();
        missingOptionC.setOptionC("   ");

        SaveGeneratedQuestionsRequest request = SaveGeneratedQuestionsRequest.builder()
                .questions(List.of(validMcq(), missingOptionC))
                .build();

        BadRequestException ex = assertThrows(
                BadRequestException.class,
                () -> questionService.saveGeneratedQuestions(request)
        );

        assertTrue(ex.getMessage().contains("Question 2"));
        assertTrue(ex.getMessage().contains("Option C"));
        verify(questionRepository, never()).saveAll(anyList());
    }

    @Test
    void saveGeneratedQuestions_savesValidTrimmedMcq() {
        Exam exam = Exam.builder().id(UUID.randomUUID()).stack("Java").title("Java Exam").build();
        when(examRepository.findAll()).thenReturn(List.of(exam));
        when(duplicateDetectionService.getExistingNormalizedTexts(anyString())).thenReturn(new java.util.HashSet<>());
        when(duplicateDetectionService.normalize(anyString())).thenAnswer(inv -> inv.getArgument(0, String.class).trim().toLowerCase());
        when(questionRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        GeneratedQuestionDTO draft = validMcq();
        draft.setQuestionText("  " + draft.getQuestionText() + "  ");
        draft.setOptionA("  O(1) average case  ");

        SaveGeneratedQuestionsRequest request = SaveGeneratedQuestionsRequest.builder()
                .questions(List.of(draft))
                .build();

        List<Question> saved = questionService.saveGeneratedQuestions(request);

        assertEquals(1, saved.size());
        assertEquals("What is the time complexity of HashMap lookup?", saved.get(0).getQuestionText());
        assertEquals("O(1) average case", saved.get(0).getOptionA());
        verify(questionRepository, times(1)).saveAll(anyList());
    }

    @Test
    void geminiControllerSave_returnsBadRequestForEmptyDraft() {
        GeminiController controller = new GeminiController(questionService);

        GeneratedQuestionDTO emptyDraft = GeneratedQuestionDTO.builder()
                .questionText("")
                .type("MCQ")
                .optionA("")
                .optionB("B")
                .optionC("C")
                .optionD("D")
                .correctOption("A")
                .build();

        SaveGeneratedQuestionsRequest request = SaveGeneratedQuestionsRequest.builder()
                .questions(Collections.singletonList(emptyDraft))
                .build();

        ResponseEntity<ApiResponse<Object>> response = controller.save(request);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody());
        assertFalse(response.getBody().isSuccess());
        assertTrue(response.getBody().getMessage().contains("Question text"));
    }
}
