package com.oryfolks.certify.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oryfolks.certify.dto.GenerateQuestionRequest;
import com.oryfolks.certify.dto.GeneratedQuestionDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import org.springframework.http.client.SimpleClientHttpRequestFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * GeminiService — AI question generator supporting Groq Cloud (gsk_...),
 * Grok (xAI), and Google Gemini API, with fallback to local question
 * generation.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GeminiService {

    @Value("${groq.api.key:}")
    private String groqApiKey;

    @Value("${groq.api.url:https://api.groq.com/openai/v1/chat/completions}")
    private String groqApiUrl;

    @Value("${groq.api.model:openai/gpt-oss-120b}")
    private String groqModel;

    @Value("${grok.api.key:}")
    private String grokApiKey;

    @Value("${grok.api.url:https://api.x.ai/v1/chat/completions}")
    private String grokApiUrl;

    @Value("${grok.api.model:grok-2-latest}")
    private String grokModel;

    @Value("${gemini.api.key:}")
    private String geminiApiKey;

    @Value("${gemini.api.url:https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent}")
    private String geminiApiUrl;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RestTemplate restTemplate = new RestTemplate();
    private final Map<String, List<String>> discoveredModelsCache = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Reads a configuration value dynamically from the local .env file (if present)
     * so that developer updates to API keys are picked up immediately without restarting the server.
     * Falls back to the Spring @Value injected property.
     */
    private String getLiveConfig(String envKey, String fallbackValue) {
        try {
            java.io.File envFile = new java.io.File(".env");
            if (envFile.exists() && envFile.canRead()) {
                List<String> lines = java.nio.file.Files.readAllLines(envFile.toPath());
                for (String line : lines) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("#") || !trimmed.contains("=")) continue;
                    int eq = trimmed.indexOf('=');
                    String k = trimmed.substring(0, eq).trim();
                    String v = trimmed.substring(eq + 1).trim();
                    if (k.equalsIgnoreCase(envKey)) {
                        if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                            v = v.substring(1, v.length() - 1);
                        }
                        if (!v.isBlank()) {
                            return v.trim();
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return (fallbackValue != null && !fallbackValue.isBlank()) ? fallbackValue.trim() : "";
    }

    /**
     * Automatically queries the Groq /models API using the provided key to discover
     * which models are active and available for that specific account.
     * Filters out non-chat models (audio transcription, safety classifiers, embeddings)
     * and sorts the remaining chat models by capability preference.
     */
    private List<String> discoverAvailableGroqModels(String key) {
        if (key == null || key.isBlank()) return java.util.Collections.emptyList();

        return discoveredModelsCache.computeIfAbsent(key, k -> {
            List<String> discovered = new ArrayList<>();
            try {
                HttpHeaders headers = new HttpHeaders();
                headers.setBearerAuth(k);
                headers.set("User-Agent", "exam-engine-backend");
                HttpEntity<Void> entity = new HttpEntity<>(headers);

                RestTemplate quickClient = new RestTemplate();
                SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
                factory.setConnectTimeout(3000);
                factory.setReadTimeout(3000);
                quickClient.setRequestFactory(factory);

                String modelsUrl = "https://api.groq.com/openai/v1/models";
                ResponseEntity<String> response = quickClient.exchange(modelsUrl, HttpMethod.GET, entity, String.class);
                if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                    JsonNode root = objectMapper.readTree(response.getBody());
                    JsonNode dataNode = root.path("data");
                    if (dataNode.isArray()) {
                        List<String> rawModels = new ArrayList<>();
                        for (JsonNode m : dataNode) {
                            String id = m.path("id").asText();
                            if (id != null && !id.isBlank()) {
                                String lower = id.toLowerCase();
                                if (!lower.contains("whisper") && !lower.contains("guard") && !lower.contains("embed")
                                        && !lower.contains("tts") && !lower.contains("audio")) {
                                    rawModels.add(id);
                                }
                            }
                        }

                        // Order by capability ranking
                        List<String> preferences = List.of(
                                "openai/gpt-oss-120b",
                                "llama-3.3-70b-versatile",
                                "llama-3.1-70b-versatile",
                                "qwen/qwen3.8-27b",
                                "llama-3.1-8b-instant",
                                "openai/gpt-oss-20b",
                                "allam-2-7b"
                        );

                        for (String pref : preferences) {
                            if (rawModels.contains(pref)) {
                                discovered.add(pref);
                            }
                        }
                        for (String raw : rawModels) {
                            if (!discovered.contains(raw)) {
                                discovered.add(raw);
                            }
                        }
                        log.info("Auto-discovered {} available chat models for Groq key. Preferred model: {}",
                                discovered.size(), discovered.isEmpty() ? "none" : discovered.get(0));
                    }
                }
            } catch (Exception e) {
                log.warn("Could not query Groq models endpoint ({}). Using static preference list.", e.getMessage());
            }

            if (discovered.isEmpty()) {
                discovered.addAll(List.of(
                        "openai/gpt-oss-120b",
                        "qwen/qwen3.8-27b",
                        "openai/gpt-oss-20b",
                        "allam-2-7b",
                        "llama-3.3-70b-versatile",
                        "llama-3.1-8b-instant"
                ));
            }
            return discovered;
        });
    }

    /** Generate N questions using auto-detected AI providers (Groq, Gemini, Grok) or local fallback. */
    public List<GeneratedQuestionDTO> generate(GenerateQuestionRequest req) {
        // If difficulty is null/blank or NONE: use 50% Easy, 30% Medium, 20% Hard distribution
        if (req.getDifficulty() == null || req.getDifficulty().isBlank() || "NONE".equalsIgnoreCase(req.getDifficulty())) {
            return generateWithDistribution(req);
        }

        if ("MANUAL".equalsIgnoreCase(req.getDifficulty()) || "MANUAL".equalsIgnoreCase(req.getDifficultyMode())) {
            return generateWithManualDistribution(req);
        }

        return generateSingle(req);
    }

    /**
     * Generate with 50% Easy / 30% Medium / 20% Hard distribution.
     * Allocates counts using integer floor and assigns remainder to Easy
     * to guarantee exactly req.count total questions.
     */
    private List<GeneratedQuestionDTO> generateWithDistribution(GenerateQuestionRequest req) {
        int total = (req.getCount() != null && req.getCount() > 0) ? req.getCount() : 10;

        int easyCount  = (int) Math.floor(total * 0.50);
        int mediumCount = (int) Math.floor(total * 0.30);
        int hardCount  = (int) Math.floor(total * 0.20);

        // Assign any remainder to Easy to guarantee exact total
        int remainder = total - easyCount - mediumCount - hardCount;
        easyCount += remainder;

        log.info("Auto-distributing {} questions: {} Easy, {} Medium, {} Hard", total, easyCount, mediumCount, hardCount);

        List<GeneratedQuestionDTO> all = new ArrayList<>();

        if (easyCount > 0) {
            GenerateQuestionRequest easyReq = GenerateQuestionRequest.builder()
                    .stack(req.getStack()).level(req.getLevel())
                    .difficulty("EASY").type(req.getType())
                    .count(easyCount).topic(req.getTopic()).examId(req.getExamId())
                    .build();
            all.addAll(generateSingle(easyReq));
        }
        if (mediumCount > 0) {
            try { Thread.sleep(1200); } catch (InterruptedException ignored) {}
            GenerateQuestionRequest medReq = GenerateQuestionRequest.builder()
                    .stack(req.getStack()).level(req.getLevel())
                    .difficulty("MEDIUM").type(req.getType())
                    .count(mediumCount).topic(req.getTopic()).examId(req.getExamId())
                    .build();
            all.addAll(generateSingle(medReq));
        }
        if (hardCount > 0) {
            try { Thread.sleep(1200); } catch (InterruptedException ignored) {}
            GenerateQuestionRequest hardReq = GenerateQuestionRequest.builder()
                    .stack(req.getStack()).level(req.getLevel())
                    .difficulty("HARD").type(req.getType())
                    .count(hardCount).topic(req.getTopic()).examId(req.getExamId())
                    .build();
            all.addAll(generateSingle(hardReq));
        }

        // Validate distribution and fix any incorrectly tagged questions
        all = enforceDistribution(all, easyCount, mediumCount, hardCount);

        log.info("Distribution result: {} Easy, {} Medium, {} Hard",
                all.stream().filter(q -> "EASY".equalsIgnoreCase(q.getDifficulty())).count(),
                all.stream().filter(q -> "MEDIUM".equalsIgnoreCase(q.getDifficulty())).count(),
                all.stream().filter(q -> "HARD".equalsIgnoreCase(q.getDifficulty())).count());
        return all;
    }

    /** Generate questions using user-specified manual percentage distribution. */
    private List<GeneratedQuestionDTO> generateWithManualDistribution(GenerateQuestionRequest req) {
        int total = (req.getCount() != null && req.getCount() > 0) ? req.getCount() : 10;

        int bPct = req.getBeginnerPct() != null ? req.getBeginnerPct() : 40;
        int iPct = req.getIntermediatePct() != null ? req.getIntermediatePct() : 40;
        int aPct = req.getAdvancedPct() != null ? req.getAdvancedPct() : 20;

        com.oryfolks.certify.util.DifficultyCalculator.DifficultyCounts counts = 
                com.oryfolks.certify.util.DifficultyCalculator.calculateCounts(total, bPct, iPct, aPct);

        int easyCount = counts.getBeginner();
        int mediumCount = counts.getIntermediate();
        int hardCount = counts.getAdvanced();

        log.info("Manual-distributing {} questions: {} Easy, {} Medium, {} Hard (distribution: {}% / {}% / {}%)", 
            total, easyCount, mediumCount, hardCount, bPct, iPct, aPct);

        List<GeneratedQuestionDTO> all = new ArrayList<>();

        if (easyCount > 0) {
            GenerateQuestionRequest easyReq = GenerateQuestionRequest.builder()
                    .stack(req.getStack()).level(req.getLevel())
                    .difficulty("EASY").type(req.getType())
                    .count(easyCount).topic(req.getTopic()).examId(req.getExamId())
                    .build();
            all.addAll(generateSingle(easyReq));
        }
        if (mediumCount > 0) {
            try { Thread.sleep(1200); } catch (InterruptedException ignored) {}
            GenerateQuestionRequest medReq = GenerateQuestionRequest.builder()
                    .stack(req.getStack()).level(req.getLevel())
                    .difficulty("MEDIUM").type(req.getType())
                    .count(mediumCount).topic(req.getTopic()).examId(req.getExamId())
                    .build();
            all.addAll(generateSingle(medReq));
        }
        if (hardCount > 0) {
            try { Thread.sleep(1200); } catch (InterruptedException ignored) {}
            GenerateQuestionRequest hardReq = GenerateQuestionRequest.builder()
                    .stack(req.getStack()).level(req.getLevel())
                    .difficulty("HARD").type(req.getType())
                    .count(hardCount).topic(req.getTopic()).examId(req.getExamId())
                    .build();
            all.addAll(generateSingle(hardReq));
        }

        // Validate distribution and fix any tags if AI returned wrong labels
        all = enforceDistribution(all, easyCount, mediumCount, hardCount);

        return all;
    }
    /** Delegate to the correct AI provider automatically based on key prefix (Groq, Gemini, Grok) with failover. */
    private List<GeneratedQuestionDTO> generateSingle(GenerateQuestionRequest req) {
        String activeGroqKey = getLiveConfig("GROQ_API_KEY", groqApiKey);
        String activeGrokKey = getLiveConfig("GROK_API_KEY", grokApiKey);
        String activeGeminiKey = getLiveConfig("GEMINI_API_KEY", geminiApiKey);
        String configuredGroqModel = getLiveConfig("GROQ_MODEL", groqModel);
        String configuredGrokModel = getLiveConfig("GROK_MODEL", grokModel);

        List<String> keys = new ArrayList<>();
        if (!activeGroqKey.isBlank()) keys.add(activeGroqKey);
        if (!activeGrokKey.isBlank()) keys.add(activeGrokKey);
        if (!activeGeminiKey.isBlank()) keys.add(activeGeminiKey);

        for (String key : keys) {
            try {
                if (key.startsWith("gsk_")) {
                    log.info("Auto-detected Groq API Key. Auto-discovering models for key...");
                    List<GeneratedQuestionDTO> res = generateWithOpenAiFormat(req, key, groqApiUrl, configuredGroqModel, "Groq");
                    if (res != null && !res.isEmpty() && !"AI_FALLBACK".equals(res.get(0).getSource())) {
                        return res;
                    }
                } else if (key.startsWith("AIzaSy")) {
                    log.info("Auto-detected Gemini API Key. Calling Google Gemini AI...");
                    List<GeneratedQuestionDTO> res = generateWithGemini(req, key);
                    if (res != null && !res.isEmpty() && !"AI_FALLBACK".equals(res.get(0).getSource())) {
                        return res;
                    }
                } else if (key.startsWith("xai-")) {
                    log.info("Auto-detected Grok API Key. Calling Grok AI...");
                    List<GeneratedQuestionDTO> res = generateWithOpenAiFormat(req, key, grokApiUrl, configuredGrokModel, "Grok");
                    if (res != null && !res.isEmpty() && !"AI_FALLBACK".equals(res.get(0).getSource())) {
                        return res;
                    }
                } else {
                    log.info("Testing generic API key with Groq format...");
                    List<GeneratedQuestionDTO> res = generateWithOpenAiFormat(req, key, groqApiUrl, configuredGroqModel, "Groq");
                    if (res != null && !res.isEmpty() && !"AI_FALLBACK".equals(res.get(0).getSource())) {
                        return res;
                    }
                }
            } catch (Exception e) {
                log.warn("AI API key attempt failed: {}, trying next key...", e.getMessage());
            }
        }

        log.warn("All configured AI keys failed or none provided. Using local question fallback.");
        return generateLocalFallback(req);
    }

    /**
     * Validates distribution after generation and force-corrects difficulty tags
     * if AI returned incorrect labels (ensuring stored data is always accurate).
     */
    private List<GeneratedQuestionDTO> enforceDistribution(
            List<GeneratedQuestionDTO> questions, int expectedEasy, int expectedMedium, int expectedHard) {
        List<GeneratedQuestionDTO> result = new ArrayList<>(questions);
        // Reassign the first N questions per difficulty bucket in order (Easy -> Medium -> Hard)
        // Only applies if AI returned wrong tags; normally questions already have correct tags.
        int easyAssigned = 0, medAssigned = 0, hardAssigned = 0;
        for (int i = 0; i < result.size(); i++) {
            GeneratedQuestionDTO q = result.get(i);
            String currentDiff = q.getDifficulty() != null ? q.getDifficulty().toUpperCase() : "";
            if ("EASY".equals(currentDiff) && easyAssigned < expectedEasy) {
                easyAssigned++;
            } else if ("MEDIUM".equals(currentDiff) && medAssigned < expectedMedium) {
                medAssigned++;
            } else if ("HARD".equals(currentDiff) && hardAssigned < expectedHard) {
                hardAssigned++;
            } else {
                // Fix: assign based on remaining quotas
                if (easyAssigned < expectedEasy) {
                    result.set(i, withDifficulty(q, "EASY", 1)); easyAssigned++;
                } else if (medAssigned < expectedMedium) {
                    result.set(i, withDifficulty(q, "MEDIUM", 2)); medAssigned++;
                } else {
                    result.set(i, withDifficulty(q, "HARD", 3)); hardAssigned++;
                }
            }
        }
        return result;
    }

    private GeneratedQuestionDTO withDifficulty(GeneratedQuestionDTO q, String diff, int marks) {
        return GeneratedQuestionDTO.builder()
                .tempId(q.getTempId()).questionText(q.getQuestionText()).codeSnippet(q.getCodeSnippet())
                .stack(q.getStack()).type(q.getType()).level(q.getLevel())
                .difficulty(diff).marks(marks)
                .optionA(q.getOptionA()).optionB(q.getOptionB()).optionC(q.getOptionC()).optionD(q.getOptionD())
                .correctOption(q.getCorrectOption()).source(q.getSource()).aiModel(q.getAiModel())
                .examId(q.getExamId()).build();
    }

    private List<GeneratedQuestionDTO> generateWithOpenAiFormat(GenerateQuestionRequest req, String key,
            String endpointUrl, String primaryModel, String providerName) {
        String prompt = buildPrompt(req);

        List<String> modelsToTry = new ArrayList<>();
        if ("Groq".equalsIgnoreCase(providerName)) {
            List<String> available = discoverAvailableGroqModels(key);
            // If primaryModel was explicitly configured and is in the available list, put it first
            if (primaryModel != null && !primaryModel.isBlank() && available.contains(primaryModel.trim())) {
                modelsToTry.add(primaryModel.trim());
            } else if (primaryModel != null && !primaryModel.isBlank()) {
                log.info("Configured model '{}' is not present in available models for this key. Auto-selected top model: {}",
                        primaryModel.trim(), available.isEmpty() ? "none" : available.get(0));
            }
            // Append all available models in priority order
            for (String m : available) {
                if (!modelsToTry.contains(m)) {
                    modelsToTry.add(m);
                }
            }
        } else if ("Grok".equalsIgnoreCase(providerName)) {
            List<String> grokModels = List.of("grok-2-latest", "grok-2", "grok-beta");
            if (primaryModel != null && !primaryModel.isBlank() && grokModels.contains(primaryModel.trim())) {
                modelsToTry.add(primaryModel.trim());
            }
            for (String m : grokModels) {
                if (!modelsToTry.contains(m)) {
                    modelsToTry.add(m);
                }
            }
        } else {
            if (primaryModel != null && !primaryModel.isBlank()) {
                modelsToTry.add(primaryModel.trim());
            }
        }

        for (String selectedModel : modelsToTry) {
            Map<String, Object> requestBody = Map.of(
                    "model", selectedModel,
                    "messages", List.of(
                            Map.of("role", "system", "content",
                                    "You are an expert technical exam question author. Respond ONLY with a valid JSON array."),
                            Map.of("role", "user", "content", prompt)),
                    "temperature", 0.7);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(key);
            headers.set("User-Agent", "exam-engine-backend");

            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);

            try {
                log.info("Calling {} API with model: {}...", providerName, selectedModel);
                ResponseEntity<String> response = restTemplate.postForEntity(endpointUrl, entity, String.class);
                List<GeneratedQuestionDTO> res = parseOpenAiResponse(response.getBody(), req, providerName + " (" + selectedModel + ")");
                if (res != null && !res.isEmpty() && !"AI_FALLBACK".equals(res.get(0).getSource())) {
                    return res;
                }
            } catch (Exception e) {
                String errStr = e.getMessage() != null ? e.getMessage() : "";
                log.warn("{} API call failed with model {} ({}), trying next model...", providerName, selectedModel, errStr);
                if (errStr.contains("429") || errStr.contains("Too Many Requests") || errStr.contains("Rate limit")) {
                    try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                }
            }
        }

        log.warn("All models for provider {} failed.", providerName);
        return generateLocalFallback(req);
    }

    private List<GeneratedQuestionDTO> generateWithGemini(GenerateQuestionRequest req, String key) {
        String prompt = buildPrompt(req);

        Map<String, Object> requestBody = Map.of(
                "contents", List.of(
                        Map.of("parts", List.of(Map.of("text", prompt)))),
                "generationConfig", Map.of(
                        "temperature", 0.7,
                        "maxOutputTokens", 4096,
                        "responseMimeType", "application/json"));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("User-Agent", "exam-engine-backend");

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);

        List<String> geminiModels = List.of("gemini-2.5-flash", "gemini-1.5-flash", "gemini-2.0-flash", "gemini-1.5-pro");
        for (String gModel : geminiModels) {
            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + gModel + ":generateContent?key=" + key;
            try {
                log.info("Calling Gemini API with model: {}...", gModel);
                ResponseEntity<String> response = restTemplate.postForEntity(url, entity, String.class);
                return parseGeminiResponse(response.getBody(), req);
            } catch (Exception e) {
                String errStr = e.getMessage() != null ? e.getMessage() : "";
                log.warn("Gemini model {} failed ({}), trying next model...", gModel, errStr);
                if (errStr.contains("429") || errStr.contains("Too Many Requests") || errStr.contains("Rate limit")) {
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                }
            }
        }

        log.warn("All Gemini models failed, generating local question fallback.");
        return generateLocalFallback(req);
    }

    private List<GeneratedQuestionDTO> generateLocalFallback(GenerateQuestionRequest req) {
        int count = (req.getCount() != null && req.getCount() > 0) ? req.getCount() : 10;
        String stack = req.getStack() != null ? req.getStack() : "Java";
        String level = req.getLevel() != null ? req.getLevel() : "L3";
        String difficulty = (req.getDifficulty() != null && !req.getDifficulty().isBlank())
                ? req.getDifficulty() : "MEDIUM";
        String type = req.getType() != null ? req.getType() : "MCQ";
        int marks = "HARD".equalsIgnoreCase(difficulty) ? 3 : ("MEDIUM".equalsIgnoreCase(difficulty) ? 2 : 1);

        List<GeneratedQuestionDTO> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(GeneratedQuestionDTO.builder()
                    .tempId("gen-" + i + "-" + System.currentTimeMillis())
                    .questionText(String.format("What is the primary function of %s concept #%d in %s development?",
                            stack, i + 1, type))
                    .codeSnippet("CODING".equalsIgnoreCase(type) ? String.format(
                            "// Sample %s code snippet\npublic class Demo {\n  public static void main(String[] args) {\n    System.out.println(\"Test %d\");\n  }\n}",
                            stack, i + 1) : "")
                    .stack(stack)
                    .type(type)
                    .level(level)
                    .difficulty(difficulty)
                    .marks(marks)
                    .optionA(String.format("Optimizes memory allocation and execution speed for %s", stack))
                    .optionB("Provides thread-safe access across concurrent threads")
                    .optionC("Handles unhandled exceptions in asynchronous operations")
                    .optionD("Enforces static type checking at compile time")
                    .correctOption("A")
                    .source("AI_FALLBACK")
                    .aiModel("Local-Fallback")
                    .examId(req.getExamId())
                    .build());
        }
        return list;
    }

    /** Regenerate a single question. */
    public GeneratedQuestionDTO regenerate(GeneratedQuestionDTO original) {
        GenerateQuestionRequest req = GenerateQuestionRequest.builder()
                .stack(original.getStack())
                .level(original.getLevel())
                .difficulty(original.getDifficulty())
                .type(original.getType())
                .count(1)
                .examId(original.getExamId())
                .build();
        List<GeneratedQuestionDTO> results = generate(req);
        return results.isEmpty() ? original : results.get(0);
    }

    private String buildPrompt(GenerateQuestionRequest req) {
        int count = (req.getCount() != null && req.getCount() > 0) ? req.getCount() : 10;
        String difficulty = (req.getDifficulty() != null && !req.getDifficulty().isBlank())
                ? req.getDifficulty() : "MEDIUM";
        String stack = req.getStack() != null ? req.getStack() : "Java";
        String topicClause;
        if (req.getTopic() != null && !req.getTopic().isBlank()) {
            topicClause = "Allowed / Focus Topic(s): " + req.getTopic() + ". ";
        } else {
            String allowedTopics;
            if ("Java".equalsIgnoreCase(stack)) {
                allowedTopics = "OOP Concepts, Collections, Exception Handling, Multithreading, Streams & Lambdas, JVM & Memory Management, Generics, I/O & File Handling";
            } else if ("Python".equalsIgnoreCase(stack)) {
                allowedTopics = "OOP Concepts, Data Structures, Decorators & Generators, Exception Handling, File I/O, Concurrency & Async, Functions & Lambdas";
            } else if ("React".equalsIgnoreCase(stack)) {
                allowedTopics = "Components & JSX, Hooks & State, Lifecycle & Effects, Routing, Context API, Performance Optimization";
            } else if ("Node".equalsIgnoreCase(stack) || "NodeJS".equalsIgnoreCase(stack)) {
                allowedTopics = "Event Loop & Async, Modules & NPM, Express & HTTP, Streams & Buffers, Error Handling, File System";
            } else if ("SQL".equalsIgnoreCase(stack)) {
                allowedTopics = "SQL Joins, Aggregations & Grouping, Subqueries & CTEs, Indexing & Optimization, DDL & Constraints";
            } else {
                allowedTopics = "Core Fundamentals, Architecture & Design, Exception Handling, Data Structures";
            }
            topicClause = "Allowed topics to tag each question: [" + allowedTopics + "]. ";
        }

        return """
                You are an expert technical exam question writer for a software engineering certification platform.

                Generate exactly %d multiple-choice question(s) with the following requirements:
                - Technology Stack: %s
                - Difficulty Level: %s (L1=Beginner, L2=Elementary, L3=Intermediate, L4=Advanced, L5=Expert)
                - Difficulty Tag: %s (EASY, MEDIUM, HARD)
                - Question Type: %s
                - %s

                Rules:
                1. Each question must have exactly 4 options (A, B, C, D).
                2. Only one option is correct.
                3. Options must be realistic and plausible (no trick options).
                4. For CODING type, include a short code snippet in the codeSnippet field (or empty string if not needed).
                5. marks should be 1 for EASY, 2 for MEDIUM, 3 for HARD.
                6. Each question MUST include a specific "topic" field from the allowed topics list (NEVER just the stack name).

                Respond ONLY with a valid JSON array (no markdown code blocks, no explanation):
                [
                  {
                    "topic": "Specific Topic Name",
                    "questionText": "...",
                    "codeSnippet": "...",
                    "optionA": "...",
                    "optionB": "...",
                    "optionC": "...",
                    "optionD": "...",
                    "correctOption": "A",
                    "marks": 1
                  }
                ]
                """
                .formatted(count, stack, req.getLevel(), difficulty, req.getType(), topicClause);
    }

    private List<GeneratedQuestionDTO> parseOpenAiResponse(String responseBody, GenerateQuestionRequest req,
            String modelName) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            String jsonText = root.path("choices").get(0).path("message").path("content").asText();
            return parseQuestionsJsonString(jsonText, req, modelName);
        } catch (Exception e) {
            log.warn("Failed to parse OpenAI-format JSON response: {}", e.getMessage());
            return generateLocalFallback(req);
        }
    }

    private List<GeneratedQuestionDTO> parseGeminiResponse(String responseBody, GenerateQuestionRequest req) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            String jsonText = root.path("candidates").get(0).path("content").path("parts").get(0).path("text").asText();
            return parseQuestionsJsonString(jsonText, req, "Gemini-2.5-Flash");
        } catch (Exception e) {
            log.warn("Failed to parse Gemini response: {}", e.getMessage());
            return generateLocalFallback(req);
        }
    }

    private List<GeneratedQuestionDTO> parseQuestionsJsonString(String jsonText, GenerateQuestionRequest req,
            String modelName) {
        List<GeneratedQuestionDTO> result = new ArrayList<>();
        try {
            String cleanText = jsonText.trim();
            if (cleanText.startsWith("```json")) {
                cleanText = cleanText.substring(7);
            } else if (cleanText.startsWith("```")) {
                cleanText = cleanText.substring(3);
            }
            if (cleanText.endsWith("```")) {
                cleanText = cleanText.substring(0, cleanText.length() - 3);
            }
            cleanText = cleanText.trim();

            List<Map<String, Object>> questions = objectMapper.readValue(cleanText, new TypeReference<>() {
            });

            for (int i = 0; i < questions.size(); i++) {
                Map<String, Object> q = questions.get(i);
                String topicVal = str(q, "topic");
                if (topicVal == null || topicVal.isBlank()) {
                    topicVal = (req.getTopic() != null && !req.getTopic().isBlank()) ? req.getTopic() : "General";
                }

                result.add(GeneratedQuestionDTO.builder()
                        .tempId("gen-" + i + "-" + System.currentTimeMillis())
                        .questionText(str(q, "questionText"))
                        .codeSnippet(str(q, "codeSnippet"))
                        .stack(req.getStack())
                        .topic(topicVal)
                        .type(req.getType())
                        .level(req.getLevel())
                        .difficulty(req.getDifficulty())
                        .marks(num(q, "marks"))
                        .optionA(str(q, "optionA"))
                        .optionB(str(q, "optionB"))
                        .optionC(str(q, "optionC"))
                        .optionD(str(q, "optionD"))
                        .correctOption(str(q, "correctOption"))
                        .source("AI")
                        .aiModel(modelName)
                        .examId(req.getExamId())
                        .build());
            }
        } catch (Exception e) {
            log.error("Failed to parse AI JSON array: {}", e.getMessage());
            return generateLocalFallback(req);
        }
        return result;
    }

    private String str(Map<String, Object> map, String key) {
        Object val = map.get(key);
        return val != null ? val.toString() : "";
    }

    private Integer num(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (val == null)
            return 1;
        try {
            return Integer.parseInt(val.toString());
        } catch (Exception e) {
            return 1;
        }
    }

    public record AiCompletion(String text, String model) {}

    private RestTemplate getAiCompletionRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(25000);
        return new RestTemplate(factory);
    }

    /**
     * Completes a generic JSON prompt using the existing AI provider chain (Groq -> Grok -> Gemini).
     * Uses 5s connect timeout / 25s read timeout, temperature 0.2.
     * Returns Optional.empty() if no keys are set or if all providers fail. Never throws.
     */
    public Optional<AiCompletion> completeJson(String systemPrompt, String userPrompt) {
        RestTemplate client = getAiCompletionRestTemplate();

        // 1. Try Groq
        String liveGroqKey = getLiveConfig("GROQ_API_KEY", groqApiKey);
        if (!liveGroqKey.isBlank()) {
            List<String> groqModels = discoverAvailableGroqModels(liveGroqKey);
            for (String activeGroqModel : groqModels) {
                try {
                    Map<String, Object> requestBody = Map.of(
                            "model", activeGroqModel,
                            "messages", List.of(
                                    Map.of("role", "system", "content", systemPrompt != null ? systemPrompt : ""),
                                    Map.of("role", "user", "content", userPrompt != null ? userPrompt : "")
                            ),
                            "temperature", 0.2
                    );
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.APPLICATION_JSON);
                    headers.setBearerAuth(liveGroqKey);
                    headers.set("User-Agent", "exam-engine-backend");
                    HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);

                    ResponseEntity<String> response = client.postForEntity(groqApiUrl, entity, String.class);
                    if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                        JsonNode root = objectMapper.readTree(response.getBody());
                        String content = root.path("choices").get(0).path("message").path("content").asText();
                        if (content != null && !content.isBlank()) {
                            return Optional.of(new AiCompletion(content.trim(), "Groq (" + activeGroqModel + ")"));
                        }
                    }
                } catch (Exception e) {
                    log.warn("Groq completeJson call failed with model {}: {}", activeGroqModel, e.getMessage());
                }
            }
        }

        // 2. Try Grok
        if (grokApiKey != null && !grokApiKey.trim().isBlank()) {
            try {
                String activeGrokModel = (grokModel != null && !grokModel.isBlank()) ? grokModel.trim() : "grok-2-latest";
                Map<String, Object> requestBody = Map.of(
                        "model", activeGrokModel,
                        "messages", List.of(
                                Map.of("role", "system", "content", systemPrompt != null ? systemPrompt : ""),
                                Map.of("role", "user", "content", userPrompt != null ? userPrompt : "")
                        ),
                        "temperature", 0.2
                );
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.setBearerAuth(grokApiKey.trim());
                HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);

                ResponseEntity<String> response = client.postForEntity(grokApiUrl, entity, String.class);
                if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                    JsonNode root = objectMapper.readTree(response.getBody());
                    String content = root.path("choices").get(0).path("message").path("content").asText();
                    if (content != null && !content.isBlank()) {
                        return Optional.of(new AiCompletion(content.trim(), "Grok (" + activeGrokModel + ")"));
                    }
                }
            } catch (Exception e) {
                log.warn("Grok completeJson call failed: {}", e.getMessage());
            }
        }

        // 3. Try Gemini
        if (geminiApiKey != null && !geminiApiKey.trim().isBlank()) {
            try {
                String fullPrompt = (systemPrompt != null && !systemPrompt.isBlank())
                        ? systemPrompt + "\n\n" + userPrompt
                        : userPrompt;
                Map<String, Object> requestBody = Map.of(
                        "contents", List.of(
                                Map.of("parts", List.of(Map.of("text", fullPrompt)))
                        ),
                        "generationConfig", Map.of(
                                "temperature", 0.2,
                                "maxOutputTokens", 2048,
                                "responseMimeType", "application/json"
                        )
                );
                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);

                String urlWithKey = geminiApiUrl + "?key=" + geminiApiKey.trim();
                ResponseEntity<String> response = client.postForEntity(urlWithKey, entity, String.class);
                if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                    JsonNode root = objectMapper.readTree(response.getBody());
                    String content = root.path("candidates").get(0).path("content").path("parts").get(0).path("text").asText();
                    if (content != null && !content.isBlank()) {
                        return Optional.of(new AiCompletion(content.trim(), "Gemini-2.5-Flash"));
                    }
                }
            } catch (Exception e) {
                log.warn("Gemini completeJson call failed: {}", e.getMessage());
            }
        }

        return Optional.empty();
    }
}