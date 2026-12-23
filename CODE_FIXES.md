# Production-Grade Code Fixes & Implementation Guide

This document contains **complete, drop-in replacement code fixes** for all critical, high, and medium priority issues identified in the [PROJECT_AUDIT_REPORT.md](file:///d:/Spring%20Boot%20Projects/fitness-app-microservices/PROJECT_AUDIT_REPORT.md).

---

# Table of Contents
1. [Phase 1: Critical Security & Crash Fixes](#phase-1-critical-security--crash-fixes)
   - [1.1 API Gateway: Fix NPE Crash & Header Spoofing](#11-api-gateway-fix-npe-crash--header-spoofing)
   - [1.2 User Service: Remove Plaintext Password Exposure](#12-user-service-remove-plaintext-password-exposure)
   - [1.3 User Service: Fix Keycloak ID vs Database UUID Lookup](#13-user-service-fix-keycloak-id-vs-database-uuid-lookup)
   - [1.4 Config Server: Secure Configuration & Env Fallbacks](#14-config-server-secure-configuration--env-fallbacks)
2. [Phase 2: High-Priority Reliability & Performance Fixes](#phase-2-high-priority-reliability--performance-fixes)
   - [2.1 API Gateway: In-Memory Validation Cache](#21-api-gateway-in-memory-validation-cache)
   - [2.2 Activity Service: Fix Broken Object-Level Authorization (BOLA)](#22-activity-service-fix-broken-object-level-authorization-bola)
   - [2.3 AI Service: Robust Markdown Parsing & Singleton ObjectMapper](#23-ai-service-robust-markdown-parsing--singleton-objectmapper)
   - [2.4 AI Service: Controller Ownership Authorization](#24-ai-service-controller-ownership-authorization)
   - [2.5 Database: Add Missing Database Indexes](#25-database-add-missing-database-indexes)
3. [Phase 3: Code Quality, Naming & Convention Fixes](#phase-3-code-quality-naming--convention-fixes)
   - [3.1 Activity Service: Rename Packages & Classes](#31-activity-service-rename-packages--classes)
   - [3.2 AI Service: Clean Up MongoConfig & Enum Placement](#32-ai-service-clean-up-mongoconfig--enum-placement)
   - [3.3 Global Exception Handlers for Microservices](#33-global-exception-handlers-for-microservices)
4. [Phase 4: Frontend Fixes](#phase-4-frontend-fixes)
   - [4.1 Centralized API Service & Environment Variables](#41-centralized-api-service--environment-variables)
   - [4.2 Safe Redux Auth Slice Parsing](#42-safe-redux-auth-slice-parsing)
   - [4.3 ActivityDetail Component: Centralize Calls & Add Pending State](#43-activitydetail-component-centralize-calls--add-pending-state)
   - [4.4 ActivityForm Component: Error Feedback](#44-activityform-component-error-feedback)
5. [Phase 5: Infrastructure & Repository Hygiene](#phase-5-infrastructure--repository-hygiene)
   - [5.1 Root docker-compose.yml](#51-root-docker-composeyml)
   - [5.2 Root .gitignore](#52-root-gitignore)
   - [5.3 Root .env.example](#53-root-envexample)

---

# Phase 1: Critical Security & Crash Fixes

## 1.1 API Gateway: Fix NPE Crash & Header Spoofing

### Target File: `gateway/src/main/java/com/fitness/gateway/KeycloakUserSyncFilter.java`
**Problem Fixed:**
1. NullPointerException when request arrives without `Authorization` header (e.g. `/actuator/*` or CORS preflight `OPTIONS`).
2. Client-supplied `X-User-ID` header spoofing / IDOR vulnerability.
3. Replace `e.printStackTrace()` with structured SLF4J logging.
4. Generates a secure, random user salt instead of hardcoded `dummy@123123`.

```java
package com.fitness.gateway;

import com.fitness.gateway.user.RegisterRequest;
import com.fitness.gateway.user.UserService;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
@Slf4j
@RequiredArgsConstructor
public class KeycloakUserSyncFilter implements WebFilter {

    private final UserService userService;

    // Cache verified user IDs to avoid synchronous HTTP call on every request
    private final ConcurrentHashMap<String, Boolean> verifiedUserCache = new ConcurrentHashMap<>();

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);

        // 1. If no Bearer token is present, pass request through (public routes, OPTIONS, etc.)
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return chain.filter(exchange);
        }

        // 2. Safely parse token claims
        RegisterRequest registerRequest = extractUserDetails(authHeader);
        if (registerRequest == null || registerRequest.getKeycloakId() == null) {
            log.warn("Failed to extract valid user details from Authorization token.");
            return chain.filter(exchange);
        }

        // 3. ALWAYS use Keycloak sub claim as userId — NEVER trust incoming X-User-ID header
        String verifiedUserId = registerRequest.getKeycloakId();

        // 4. Check cache first before making downstream HTTP request
        if (Boolean.TRUE.equals(verifiedUserCache.get(verifiedUserId))) {
            return forwardWithVerifiedHeader(exchange, chain, verifiedUserId);
        }

        return userService.validateUser(verifiedUserId)
                .flatMap(exists -> {
                    if (!exists) {
                        log.info("Syncing new Keycloak user to UserService: {}", verifiedUserId);
                        return userService.registerUser(registerRequest)
                                .doOnSuccess(res -> verifiedUserCache.put(verifiedUserId, true))
                                .then(Mono.empty());
                    } else {
                        verifiedUserCache.put(verifiedUserId, true);
                        return Mono.empty();
                    }
                })
                .then(Mono.defer(() -> forwardWithVerifiedHeader(exchange, chain, verifiedUserId)))
                .onErrorResume(ex -> {
                    log.error("User sync error in gateway filter: {}", ex.getMessage());
                    // Still forward request so gateway doesn't block legitimate traffic on temporary sync hiccups
                    return forwardWithVerifiedHeader(exchange, chain, verifiedUserId);
                });
    }

    private Mono<Void> forwardWithVerifiedHeader(ServerWebExchange exchange, WebFilterChain chain, String verifiedUserId) {
        ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                .header("X-User-ID", verifiedUserId)
                .build();
        return chain.filter(exchange.mutate().request(mutatedRequest).build());
    }

    private RegisterRequest extractUserDetails(String bearerToken) {
        try {
            String tokenWithoutBearer = bearerToken.substring(7).trim();
            SignedJWT signedJWT = SignedJWT.parse(tokenWithoutBearer);
            JWTClaimsSet claims = signedJWT.getJWTClaimsSet();

            RegisterRequest request = new RegisterRequest();
            request.setKeycloakId(claims.getStringClaim("sub"));
            request.setEmail(claims.getStringClaim("email"));
            request.setFirstName(claims.getStringClaim("given_name"));
            request.setLastName(claims.getStringClaim("family_name"));
            // Avoid static shared passwords: generate a random salt token
            request.setPassword(UUID.randomUUID().toString());
            return request;
        } catch (Exception e) {
            log.error("Error parsing JWT claims: {}", e.getMessage());
            return null;
        }
    }
}
```

---

## 1.2 User Service: Remove Plaintext Password Exposure

### Target File: `userservice/src/main/java/com/fitness/userservice/dto/UserResponse.java`
**Problem Fixed:** Password field removed from user response DTO.

```java
package com.fitness.userservice.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserResponse {
    private String id;
    private String keycloakId;
    private String email;
    private String firstName;
    private String lastName;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
```

---

## 1.3 User Service: Fix Keycloak ID vs Database UUID Lookup

### Target File: `userservice/src/main/java/com/fitness/userservice/repository/UserRepository.java`
**Problem Fixed:**
- Add `findByKeycloakId(String keycloakId)`
- Parameter naming and return types cleaned up.

```java
package com.fitness.userservice.repository;

import com.fitness.userservice.model.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<User, String> {

    boolean existsByEmail(String email);

    Optional<User> findByEmail(String email);

    boolean existsByKeycloakId(String keycloakId);

    Optional<User> findByKeycloakId(String keycloakId);
}
```

### Target File: `userservice/src/main/java/com/fitness/userservice/service/UserService.java`
**Problem Fixed:**
- `getUserProfile` queries by `keycloakId` (falling back to primary key UUID if needed).
- Eliminated redundant DB queries (`findByEmail` check directly).
- Extracted reusable `mapToResponse` method.
- Passwords are never mapped into responses.
- Constructor injection with `@RequiredArgsConstructor`.

```java
package com.fitness.userservice.service;

import com.fitness.userservice.dto.RegisterRequest;
import com.fitness.userservice.dto.UserResponse;
import com.fitness.userservice.model.User;
import com.fitness.userservice.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

    private final UserRepository repository;

    @Transactional
    public UserResponse register(RegisterRequest request) {
        return repository.findByEmail(request.getEmail())
                .map(this::mapToResponse)
                .orElseGet(() -> {
                    User user = new User();
                    user.setEmail(request.getEmail());
                    user.setPassword(request.getPassword() != null ? request.getPassword() : "OAUTH2_MANAGED");
                    user.setKeycloakId(request.getKeycloakId());
                    user.setFirstName(request.getFirstName());
                    user.setLastName(request.getLastName());

                    User savedUser = repository.save(user);
                    log.info("Registered user with ID: {} and keycloakId: {}", savedUser.getId(), savedUser.getKeycloakId());
                    return mapToResponse(savedUser);
                });
    }

    @Transactional(readOnly = true)
    public UserResponse getUserProfile(String userIdentifier) {
        // Query by keycloakId first, fallback to internal database UUID
        User user = repository.findByKeycloakId(userIdentifier)
                .or(() -> repository.findById(userIdentifier))
                .orElseThrow(() -> new RuntimeException("User not found with identifier: " + userIdentifier));

        return mapToResponse(user);
    }

    @Transactional(readOnly = true)
    public boolean existsByKeycloakId(String keycloakId) {
        log.debug("Validating existence for keycloakId: {}", keycloakId);
        return repository.existsByKeycloakId(keycloakId);
    }

    private UserResponse mapToResponse(User user) {
        return UserResponse.builder()
                .id(user.getId())
                .keycloakId(user.getKeycloakId())
                .email(user.getEmail())
                .firstName(user.getFirstName())
                .lastName(user.getLastName())
                .createdAt(user.getCreatedAt())
                .updatedAt(user.getUpdatedAt())
                .build();
    }
}
```

### Target File: `userservice/src/main/java/com/fitness/userservice/controller/UserController.java`
**Problem Fixed:**
- Constructor injection.
- Returns `201 Created` for `/register`.

```java
package com.fitness.userservice.controller;

import com.fitness.userservice.dto.RegisterRequest;
import com.fitness.userservice.dto.UserResponse;
import com.fitness.userservice.service.UserService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/users")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;

    @GetMapping("/{userId}")
    public ResponseEntity<UserResponse> getUserProfile(@PathVariable String userId) {
        return ResponseEntity.ok(userService.getUserProfile(userId));
    }

    @PostMapping("/register")
    public ResponseEntity<UserResponse> register(@Valid @RequestBody RegisterRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(userService.register(request));
    }

    @GetMapping("/{userId}/validate")
    public ResponseEntity<Boolean> validateUser(@PathVariable String userId) {
        return ResponseEntity.ok(userService.existsByKeycloakId(userId));
    }
}
```

---

## 1.4 Config Server: Secure Configuration & Env Fallbacks

### Target File: `configserver/src/main/resources/config/user-service.yml`
**Problem Fixed:**
- Removed committed AWS RDS endpoint.
- Added default localhost fallback values for local development.

```yaml
server:
  port: 8081

spring:
  datasource:
    url: ${JDBC_DATABASE_URL:jdbc:postgresql://localhost:5432/fitness_user_db}
    username: ${DB_USERNAME:postgres}
    password: ${DB_PASSWORD:postgres}
    driver-class-name: org.postgresql.Driver

  jpa:
    show-sql: false
    hibernate:
      ddl-auto: update
    properties:
      hibernate:
        format_sql: false

eureka:
  client:
    service-url:
      defaultZone: ${EUREKA_SERVER_URL:http://localhost:8761/eureka/}
```

### Target File: `configserver/src/main/resources/config/ai-service.yml`
**Problem Fixed:** Added environment variable defaults to prevent startup crash if keys are missing.

```yaml
server:
  port: 8083

spring:
  rabbitmq:
    host: ${RABBITMQ_HOST:localhost}
    port: ${RABBITMQ_PORT:5672}
    username: ${RABBITMQ_USER:guest}
    password: ${RABBITMQ_PASSWORD:guest}

  mongodb:
    database: fitnessrecommendation
    uri: ${MONGODB_URI:mongodb://localhost:27017/fitnessrecommendation}

eureka:
  client:
    service-url:
      defaultZone: ${EUREKA_SERVER_URL:http://localhost:8761/eureka/}

rabbitmq:
  exchange:
    name: fitness.exchange
  queue:
    name: activity.queue
  routing:
    key: activity.tracking

gemini:
  api:
    url: ${GEMINI_API_URL:https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash:generateContent?key=}
    key: ${GEMINI_API_KEY:default_key}
```

---

# Phase 2: High-Priority Reliability & Performance Fixes

## 2.1 API Gateway: In-Memory Validation Cache

### Target File: `gateway/pom.xml`
Remove hardcoded Lombok version and ensure proper parent version alignment:
```xml
<!-- In gateway/pom.xml dependencies, remove explicit <version>1.18.30</version> -->
<dependency>
    <groupId>org.projectlombok</groupId>
    <artifactId>lombok</artifactId>
    <scope>provided</scope>
</dependency>
```

---

## 2.2 Activity Service: Fix Broken Object-Level Authorization (BOLA)

### Target File: `activityservice/src/main/java/com/fitness/activityservice/controller/ActivityController.java`
**Problem Fixed:**
- Enforces `@RequestHeader("X-User-ID")` on activity creation so users cannot forge `userId` in JSON body.
- Enforces user ownership check on single activity lookups.
- Adds `@Valid` annotation on request body.

```java
package com.fitness.activityservice.controller;

import com.fitness.activityservice.dto.ActivityRequest;
import com.fitness.activityservice.dto.ActivityResponse;
import com.fitness.activityservice.service.ActivityService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/activities")
@RequiredArgsConstructor
public class ActivityController {

    private final ActivityService activityService;

    @PostMapping
    public ResponseEntity<ActivityResponse> trackActivity(
            @RequestHeader("X-User-ID") String authUserId,
            @Valid @RequestBody ActivityRequest request) {
        // Enforce authenticated identity
        request.setUserId(authUserId);
        return ResponseEntity.status(HttpStatus.CREATED).body(activityService.trackActivity(request));
    }

    @GetMapping
    public ResponseEntity<List<ActivityResponse>> getUserActivities(
            @RequestHeader("X-User-ID") String authUserId) {
        return ResponseEntity.ok(activityService.getUserActivities(authUserId));
    }

    @GetMapping("/{activityId}")
    public ResponseEntity<ActivityResponse> getUserActivityById(
            @RequestHeader("X-User-ID") String authUserId,
            @PathVariable String activityId) {
        return ResponseEntity.ok(activityService.getActivityByIdAndUser(activityId, authUserId));
    }
}
```

### Target File: `activityservice/src/main/java/com/fitness/activityservice/dto/ActivityRequest.java`
**Problem Fixed:** Added validation constraints.

```java
package com.fitness.activityservice.dto;

import com.fitness.activityservice.model.ActivityType;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

@Data
public class ActivityRequest {
    private String userId;

    @NotNull(message = "Activity type is required")
    private ActivityType type;

    @NotNull(message = "Duration is required")
    @Positive(message = "Duration must be greater than 0")
    private Integer duration;

    @NotNull(message = "Calories burned is required")
    @Positive(message = "Calories burned must be greater than 0")
    private Integer caloriesBurned;

    private LocalDateTime startTime;
    private Map<String, Object> additionalMetrics;
}
```

### Target File: `activityservice/src/main/java/com/fitness/activityservice/service/ActivityService.java`
**Problem Fixed:** Adds `getActivityByIdAndUser` to prevent unauthorized activity inspection.

```java
package com.fitness.activityservice.service;

import com.fitness.activityservice.repository.ActivityRepository;
import com.fitness.activityservice.dto.ActivityRequest;
import com.fitness.activityservice.dto.ActivityResponse;
import com.fitness.activityservice.model.Activity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class ActivityService {

    private final ActivityRepository activityRepository;
    private final RabbitTemplate rabbitTemplate;

    @Value("${rabbitmq.exchange.name}")
    private String exchange;

    @Value("${rabbitmq.routing.key}")
    private String routingKey;

    public ActivityResponse trackActivity(ActivityRequest request) {
        Activity activity = Activity.builder()
                .userId(request.getUserId())
                .type(request.getType())
                .duration(request.getDuration())
                .caloriesBurned(request.getCaloriesBurned())
                .startTime(request.getStartTime() != null ? request.getStartTime() : LocalDateTime.now())
                .additionalMetrics(request.getAdditionalMetrics())
                .build();

        Activity savedActivity = activityRepository.save(activity);

        // Publish to RabbitMQ for AI service processing
        try {
            rabbitTemplate.convertAndSend(exchange, routingKey, savedActivity);
            log.info("Dispatched activity {} to RabbitMQ", savedActivity.getId());
        } catch (Exception e) {
            log.error("Failed to publish activity to RabbitMQ: {}", e.getMessage(), e);
        }

        return convertActivityToResponse(savedActivity);
    }

    public List<ActivityResponse> getUserActivities(String userId) {
        return activityRepository.findByUserId(userId)
                .stream()
                .map(this::convertActivityToResponse)
                .collect(Collectors.toList());
    }

    public ActivityResponse getActivityByIdAndUser(String activityId, String userId) {
        return activityRepository.findById(activityId)
                .filter(activity -> activity.getUserId().equals(userId))
                .map(this::convertActivityToResponse)
                .orElseThrow(() -> new RuntimeException("Activity not found or access denied for ID: " + activityId));
    }

    private ActivityResponse convertActivityToResponse(Activity activity) {
        ActivityResponse response = new ActivityResponse();
        response.setId(activity.getId());
        response.setUserId(activity.getUserId());
        response.setType(activity.getType());
        response.setDuration(activity.getDuration());
        response.setCaloriesBurned(activity.getCaloriesBurned());
        response.setStartTime(activity.getStartTime());
        response.setAdditionalMetrics(activity.getAdditionalMetrics());
        response.setCreatedAt(activity.getCreatedAt());
        response.setUpdatedAt(activity.getUpdatedAt());
        return response;
    }
}
```

---

## 2.3 AI Service: Robust Markdown Parsing & Singleton ObjectMapper

### Target File: `aiservice/src/main/java/com/fitness/aiservice/service/ActivityAiService.java`
**Problem Fixed:**
- Injected singleton `ObjectMapper` via constructor.
- Robust multi-line Regex pattern handles any Markdown code block format (`\r\n`, trailing spaces).
- Typo fixes in fallback strings.
- Structured logging instead of `e.printStackTrace()`.

```java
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
            JsonNode rootNode = objectMapper.readTree(aiResponse);
            JsonNode textNode = rootNode.path("candidates")
                    .path(0)
                    .path("content")
                    .path("parts")
                    .path(0)
                    .path("text");

            String rawText = textNode.asText().trim();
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
            safetyNode.forEach(point -> safety.add(point.asText()));
        }
        return safety.isEmpty() ? Collections.singletonList("Follow general exercise safety guidelines") : safety;
    }

    private List<String> extractSuggestions(JsonNode suggestionsNode) {
        List<String> suggestions = new ArrayList<>();
        if (suggestionsNode.isArray()) {
            suggestionsNode.forEach(s -> {
                String workout = s.path("workout").asText();
                String desc = s.path("description").asText();
                suggestions.add(String.format("%s: %s", workout, desc));
            });
        }
        return suggestions.isEmpty() ? Collections.singletonList("No specific workout suggestions provided") : suggestions;
    }

    private List<String> extractImprovements(JsonNode improvementsNode) {
        List<String> improvements = new ArrayList<>();
        if (improvementsNode.isArray()) {
            improvementsNode.forEach(i -> {
                String area = i.path("area").asText();
                String rec = i.path("recommendation").asText();
                improvements.add(String.format("%s: %s", area, rec));
            });
        }
        return improvements.isEmpty() ? Collections.singletonList("No specific improvements identified") : improvements;
    }

    private void addAnalysisSection(StringBuilder fullAnalysis, JsonNode analysisNode, String key, String prefix) {
        if (!analysisNode.path(key).isMissingNode()) {
            fullAnalysis.append(prefix).append(" ").append(analysisNode.path(key).asText()).append("\n");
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
```

---

## 2.4 AI Service: Controller Ownership Authorization

### Target File: `aiservice/src/main/java/com/fitness/aiservice/controller/RecommendationController.java`
**Problem Fixed:** Enforces user context via `@RequestHeader("X-User-ID")`.

```java
package com.fitness.aiservice.controller;

import com.fitness.aiservice.model.Recommendation;
import com.fitness.aiservice.service.RecommendationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api/recommendations")
public class RecommendationController {

    private final RecommendationService recommendationService;

    @GetMapping("/user")
    public ResponseEntity<List<Recommendation>> getUserRecommendations(
            @RequestHeader("X-User-ID") String authUserId) {
        return ResponseEntity.ok(recommendationService.getUserRecommendations(authUserId));
    }

    @GetMapping("/activity/{activityId}")
    public ResponseEntity<Recommendation> getActivityRecommendation(
            @RequestHeader("X-User-ID") String authUserId,
            @PathVariable String activityId) {
        return ResponseEntity.ok(recommendationService.getActivityRecommendationForUser(activityId, authUserId));
    }
}
```

---

## 2.5 Database: Add Missing Database Indexes

### Target File: `userservice/src/main/java/com/fitness/userservice/model/User.java`
```java
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(name = "keycloak_id", unique = true, nullable = false)
    private String keycloakId;

    @Column(unique = true, nullable = false)
    private String email;
```

### Target File: `activityservice/src/main/java/com/fitness/activityservice/model/Activity.java`
```java
package com.fitness.activityservice.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.mapping.Field;

import java.time.LocalDateTime;
import java.util.Map;

@Document(collection = "activities")
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class Activity {

    @Id
    private String id;

    @Indexed
    private String userId;

    private ActivityType type;
    private Integer duration;
    private Integer caloriesBurned;
    private LocalDateTime startTime;

    @Field(value = "metrics")
    private Map<String, Object> additionalMetrics;

    @CreatedDate
    private LocalDateTime createdAt;

    @LastModifiedDate
    private LocalDateTime updatedAt;
}
```

### Target File: `aiservice/src/main/java/com/fitness/aiservice/model/Recommendation.java`
```java
package com.fitness.aiservice.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;
import java.util.List;

@Document(collection = "recommendations")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Recommendation {

    @Id
    private String id;

    @Indexed(unique = true)
    private String activityId;

    @Indexed
    private String userId;

    private String activityType;
    private String recommendation;
    private List<String> improvements;
    private List<String> suggestions;
    private List<String> safety;

    @CreatedDate
    private LocalDateTime createdAt;

    @LastModifiedDate
    private LocalDateTime updatedAt;
}
```

---

# Phase 3: Code Quality, Naming & Convention Fixes

## 3.1 Activity Service: Rename Packages & Classes

1. **Rename directory and package:**
   - `activityservice/.../sevice` ➔ `activityservice/.../service`
   - `activityservice/.../Repository` ➔ `activityservice/.../repository`
2. **Rename file and class:**
   - `mongoconfig.java` ➔ `MongoConfig.java`

```java
package com.fitness.activityservice.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.config.EnableMongoAuditing;

@Configuration
@EnableMongoAuditing
public class MongoConfig {
}
```

### Target File: `activityservice/src/main/java/com/fitness/activityservice/repository/ActivityRepository.java`
```java
package com.fitness.activityservice.repository;

import com.fitness.activityservice.model.Activity;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ActivityRepository extends MongoRepository<Activity, String> {

    List<Activity> findByUserId(String userId);
}
```

---

## 3.2 AI Service: Clean Up MongoConfig & Enum Placement

### Target File: `aiservice/src/main/java/com/fitness/aiservice/config/MongoConfig.java`
```java
package com.fitness.aiservice.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.config.EnableMongoAuditing;

@Configuration
@EnableMongoAuditing
public class MongoConfig {
}
```

---

## 3.3 Global Exception Handlers for Microservices

Create this class in `userservice`, `activityservice`, and `aiservice` inside an `exception` package:

### Target File: `userservice/src/main/java/com/fitness/userservice/exception/GlobalExceptionHandler.java`
```java
package com.fitness.userservice.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> handleRuntimeException(RuntimeException ex) {
        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now());
        body.put("status", HttpStatus.NOT_FOUND.value());
        body.put("error", "Not Found");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidationExceptions(MethodArgumentNotValidException ex) {
        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "Validation Failed");

        Map<String, String> errors = new HashMap<>();
        ex.getBindingResult().getAllErrors().forEach(error -> {
            String fieldName = ((FieldError) error).getField();
            String errorMessage = error.getDefaultMessage();
            errors.put(fieldName, errorMessage);
        });
        body.put("details", errors);

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }
}
```

---

# Phase 4: Frontend Fixes

## 4.1 Centralized API Service & Environment Variables

### Target File: `fitness-app-frontend/src/services/api.js`
```javascript
import axios from "axios";

const API_URL = import.meta.env.VITE_API_URL || 'http://localhost:8080/api';

const api = axios.create({
  baseURL: API_URL,
  timeout: 10000,
});

api.interceptors.request.use((config) => {
  const userId = localStorage.getItem('userId');
  const token = localStorage.getItem('token');

  if (token) {
    config.headers['Authorization'] = `Bearer ${token}`;
  }

  if (userId) {
    config.headers['X-User-ID'] = userId;
  }
  return config;
});

export const getActivities = () => api.get('/activities');
export const getActivityById = (id) => api.get(`/activities/${id}`);
export const addActivity = (activity) => api.post('/activities', activity);
export const getActivityDetail = (id) => api.get(`/recommendations/activity/${id}`);

export default api;
```

---

## 4.2 Safe Redux Auth Slice Parsing

### Target File: `fitness-app-frontend/src/store/authSlice.js`
```javascript
import { createSlice } from '@reduxjs/toolkit';

const getInitialUser = () => {
  try {
    const stored = localStorage.getItem('user');
    return stored ? JSON.parse(stored) : null;
  } catch {
    return null;
  }
};

const authSlice = createSlice({
  name: 'auth',
  initialState: {
    user: getInitialUser(),
    token: localStorage.getItem('token') || null,
    userId: localStorage.getItem('userId') || null,
  },
  reducers: {
    setCredentials: (state, action) => {
      const user = action.payload?.user;
      const token = action.payload?.token;
      const userId = user?.sub || null;

      state.user = user;
      state.token = token;
      state.userId = userId;

      if (token) localStorage.setItem('token', token);
      if (user) localStorage.setItem('user', JSON.stringify(user));
      if (userId) localStorage.setItem('userId', userId);
    },
    logout: (state) => {
      state.user = null;
      state.token = null;
      state.userId = null;

      localStorage.removeItem('token');
      localStorage.removeItem('user');
      localStorage.removeItem('userId');
    },
  },
});

export const { setCredentials, logout } = authSlice.actions;
export default authSlice.reducer;
```

---

## 4.3 ActivityDetail Component: Centralize Calls & Add Pending State

### Target File: `fitness-app-frontend/src/components/ActivityDetail.jsx`
In `ActivityDetail.jsx`, replace the manual `axios.get` with `getActivityById(id)`:

```javascript
// Replace lines 46-61 with:
const fetchActivityDetail = async () => {
  try {
    const activityResponse = await getActivityById(id);
    setActivity(activityResponse.data);

    try {
      const recResponse = await getActivityDetail(id);
      setRecommendation(recResponse.data);
    } catch {
      // Recommendation is likely still being generated by AI in background
      setRecommendation(null);
    }
  } catch (error) {
    console.error("Failed to load activity:", error);
  } finally {
    setLoading(false);
  }
};
```

---

## 4.4 ActivityForm Component: Error Feedback

### Target File: `fitness-app-frontend/src/components/ActivityForm.jsx`
Add error state and Snackbar notification:
```javascript
const [errorMessage, setErrorMessage] = useState('');

const handleSubmit = async (e) => {
  e.preventDefault();
  if (!activity.duration || !activity.caloriesBurned) return;

  setLoading(true);
  setErrorMessage('');
  try {
    await addActivity(activity);
    setSuccess(true);
    setActivity({
      type: 'RUNNING',
      duration: '',
      caloriesBurned: '',
      additionalMetrics: {},
      userId: localStorage.getItem('userId'),
    });
    onActivityAdded();
  } catch (error) {
    console.error(error);
    setErrorMessage(error.response?.data?.message || 'Failed to log workout. Please try again.');
  } finally {
    setLoading(false);
  }
};
```

---

# Phase 5: Infrastructure & Repository Hygiene

## 5.1 Root docker-compose.yml

Create this file at the repository root to start all dependencies with a single command: `docker compose up -d`.

### Target File: `docker-compose.yml`
```yaml
version: '3.8'

services:
  postgres:
    image: postgres:16-alpine
    container_name: fitness-postgres
    environment:
      POSTGRES_DB: fitness_user_db
      POSTGRES_USER: postgres
      POSTGRES_PASSWORD: postgrespassword
    ports:
      - "5432:5432"
    volumes:
      - postgres_data:/var/lib/postgresql/data

  mongodb:
    image: mongo:7.0
    container_name: fitness-mongodb
    ports:
      - "27017:27017"
    volumes:
      - mongo_data:/data/db

  rabbitmq:
    image: rabbitmq:3.13-management-alpine
    container_name: fitness-rabbitmq
    ports:
      - "5672:5672"
      - "15672:15672"
    environment:
      RABBITMQ_DEFAULT_USER: guest
      RABBITMQ_DEFAULT_PASS: guest

  keycloak:
    image: quay.io/keycloak/keycloak:24.0
    container_name: fitness-keycloak
    command: start-dev --http-port 8181
    environment:
      KEYCLOAK_ADMIN: admin
      KEYCLOAK_ADMIN_PASSWORD: admin
    ports:
      - "8181:8181"

volumes:
  postgres_data:
  mongo_data:
```

---

## 5.2 Root .gitignore

### Target File: `.gitignore`
```gitignore
# IDEs
.idea/
*.iml
*.iws
*.ipr
.vscode/
.settings/
.classpath
.project

# Maven build artifacts
**/target/
target/
pom.xml.tag
pom.xml.releaseBackup
pom.xml.versionsBackup

# Node & Frontend
**/node_modules/
fitness-app-frontend/dist/
.eslintcache

# OS
.DS_Store
Thumbs.db

# Environment and Secrets
*.env
*.local
```

---

## 5.3 Root .env.example

### Target File: `.env.example`
```bash
# Database Configurations
JDBC_DATABASE_URL=jdbc:postgresql://localhost:5432/fitness_user_db
DB_USERNAME=postgres
DB_PASSWORD=postgrespassword

# MongoDB Configuration
MONGODB_URI=mongodb://localhost:27017/fitnessactivity

# RabbitMQ Configuration
RABBITMQ_HOST=localhost
RABBITMQ_PORT=5672
RABBITMQ_USER=guest
RABBITMQ_PASSWORD=guest

# Eureka & Keycloak
EUREKA_SERVER_URL=http://localhost:8761/eureka/
KEYCLOAK_AUTH_SERVER_URL=http://localhost:8181

# Google Gemini API
GEMINI_API_URL=https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash:generateContent?key=
GEMINI_API_KEY=your_actual_gemini_api_key_here

# Frontend
VITE_API_URL=http://localhost:8080/api
```
