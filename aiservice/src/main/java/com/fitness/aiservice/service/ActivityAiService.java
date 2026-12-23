package com.fitness.aiservice.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitness.aiservice.model.Activity;
import com.fitness.aiservice.model.Recommendation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Slf4j
@RequiredArgsConstructor
public class ActivityAiService {

    private static final Pattern MARKDOWN_JSON_PATTERN = Pattern.compile("(?s)```(?:json)?\\s*(.*?)\\s*```");

    private final GeminiService geminiService;
    private final ObjectMapper objectMapper;

    public Recommendation generateRecommendation(Activity activity) {
        String prompt = createPromptForActivity(activity);
        String aiResponse = geminiService.getAnswer(prompt);
        log.info("Received raw AI response for activity: {}", activity.getId());
        return processAiResponse(activity, aiResponse);
    }

    private Recommendation processAiResponse(Activity activity, String aiResponse) {
        try {
            String rawText = aiResponse == null ? "" : aiResponse.trim();

            // Support both raw Gemini generateContent envelopes ("candidates") and pre-extracted text from GeminiService
            if (rawText.startsWith("{")) {
                JsonNode rootNode = objectMapper.readTree(rawText);
                JsonNode candidatesNode = rootNode.path("candidates");
                if (candidatesNode.isArray() && !candidatesNode.isEmpty()) {
                    rawText = candidatesNode
                            .path(0)
                            .path("content")
                            .path("parts")
                            .path(0)
                            .path("text")
                            .asText("")
                            .trim();
                }
            }

            String jsonContent = extractJsonFromText(rawText);

            JsonNode analysisJson = objectMapper.readTree(jsonContent);
            JsonNode analysisNode = analysisJson.path("analysis");

            StringBuilder fullAnalysis = new StringBuilder();
            addAnalysisSection(fullAnalysis, analysisNode, "overall", "Overall:");
            addAnalysisSection(fullAnalysis, analysisNode, "pace", "Pace:");
            addAnalysisSection(fullAnalysis, analysisNode, "heartRate", "Heart Rate:");
            addAnalysisSection(fullAnalysis, analysisNode, "caloriesBurned", "Calories Burned:");

            List<String> improvements = extractImprovements(analysisJson.path("improvements"));
            List<String> suggestions = extractSuggestions(analysisJson.path("suggestions"));
            List<String> safety = extractSafetyGuidelines(analysisJson.path("safety"));

            return Recommendation.builder()
                    .activityId(activity.getId())
                    .userId(activity.getUserId())
                    .activityType(String.valueOf(activity.getType()))
                    .recommendation(fullAnalysis.toString().trim())
                    .improvements(improvements)
                    .suggestions(suggestions)
                    .safety(safety)
                    .createdAt(LocalDateTime.now())
                    .build();

        } catch (Exception e) {
            log.error("Failed to parse AI response for activity {}: {}", activity.getId(), e.getMessage(), e);
            return createDefaultRecommendation(activity);
        }
    }

    private String extractJsonFromText(String rawText) {
        Matcher matcher = MARKDOWN_JSON_PATTERN.matcher(rawText);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        return rawText;
    }

    private Recommendation createDefaultRecommendation(Activity activity) {
        return Recommendation.builder()
                .activityId(activity.getId())
                .userId(activity.getUserId())
                .activityType(String.valueOf(activity.getType()))
                .recommendation("Great workout session! Maintain a consistent schedule and stay hydrated.")
                .improvements(Collections.singletonList("Consider gradual progressive overload in duration."))
                .suggestions(Collections.singletonList("Follow up with active recovery or light stretching."))
                .safety(Collections.singletonList("Stay well-hydrated and rest if you experience muscle fatigue."))
                .createdAt(LocalDateTime.now())
                .build();
    }

    private List<String> extractSafetyGuidelines(JsonNode safetyNode) {
        List<String> safety = new ArrayList<>();
        if (safetyNode.isArray()) {
            safetyNode.forEach(point -> {
                String text = point.asText("");
                if (!text.isBlank()) {
                    safety.add(text);
                }
            });
        }
        return safety.isEmpty() ? Collections.singletonList("Follow general exercise safety guidelines") : safety;
    }

    private List<String> extractSuggestions(JsonNode suggestionsNode) {
        List<String> suggestions = new ArrayList<>();
        if (suggestionsNode.isArray()) {
            suggestionsNode.forEach(s -> {
                String workout = s.path("workout").asText("");
                String desc = s.path("description").asText("");
                if (!workout.isBlank() || !desc.isBlank()) {
                    suggestions.add(String.format("%s: %s", workout, desc));
                }
            });
        }
        return suggestions.isEmpty() ? Collections.singletonList("No specific workout suggestions provided") : suggestions;
    }

    private List<String> extractImprovements(JsonNode improvementsNode) {
        List<String> improvements = new ArrayList<>();
        if (improvementsNode.isArray()) {
            improvementsNode.forEach(i -> {
                String area = i.path("area").asText("");
                String rec = i.path("recommendation").asText("");
                if (!area.isBlank() || !rec.isBlank()) {
                    improvements.add(String.format("%s: %s", area, rec));
                }
            });
        }
        return improvements.isEmpty() ? Collections.singletonList("No specific improvements identified") : improvements;
    }

    private void addAnalysisSection(StringBuilder fullAnalysis, JsonNode analysisNode, String key, String prefix) {
        JsonNode value = analysisNode.path(key);
        if (!value.isMissingNode() && !value.isNull() && !value.asText().isBlank()) {
            fullAnalysis.append(prefix).append(" ").append(value.asText()).append("\n");
        }
    }

    private String createPromptForActivity(Activity activity) {
        return String.format("""
        Analyze this fitness activity and provide detailed recommendations in the following EXACT JSON format:
        {
          "analysis": {
            "overall": "Overall analysis here",
            "pace": "Pace analysis here",
            "heartRate": "Heart rate analysis here",
            "caloriesBurned": "Calories analysis here"
          },
          "improvements": [
            {
              "area": "Area name",
              "recommendation": "Detailed recommendation"
            }
          ],
          "suggestions": [
            {
              "workout": "Workout name",
              "description": "Detailed workout description"
            }
          ],
          "safety": [
            "Safety point 1",
            "Safety point 2"
          ]
        }

        Analyze this activity:
        Activity Type: %s
        Duration: %d minutes
        Calories Burned: %d
        Additional Metrics: %s

        Provide detailed analysis focusing on performance, improvements, next workout suggestions, and safety guidelines.
        Return ONLY the valid JSON block enclosed in markdown.
        """,
                activity.getType(),
                activity.getDuration(),
                activity.getCaloriesBurned(),
                activity.getAdditionalMetrics() != null ? activity.getAdditionalMetrics() : "{}"
        );
    }
}
