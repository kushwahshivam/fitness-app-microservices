# PROJECT AUDIT REPORT

---

## 1. Executive Summary

| Category | Score |
| :--- | :---: |
| **Overall Project Quality** | **6.0 / 10** |
| **Production Readiness** | **3.0 / 10** |
| **Code Quality** | **6.5 / 10** |
| **Security** | **3.5 / 10** |
| **Architecture** | **6.5 / 10** |
| **Maintainability** | **6.0 / 10** |
| **Testing** | **1.0 / 10** |
| **Documentation** | **1.5 / 10** |

### Overall Assessment
The project represents a well-conceived, modern fitness tracking application using a distributed microservices architecture (Spring Cloud Gateway, Eureka Service Discovery, Spring Cloud Config Server, PostgreSQL, MongoDB, RabbitMQ, Google Gemini AI) coupled with a modern React frontend (Vite, MUI, Redux Toolkit, OAuth2 PKCE). The core business flows—user authentication sync, activity tracking, asynchronous event-driven recommendation generation via RabbitMQ, and AI analysis via Google Gemini—are conceptually sound and functionally implemented.

However, the project is **not production-ready**. It contains critical runtime crash bugs (NPE on unauthenticated gateway traffic), severe security vulnerabilities (cleartext password exposure, client-side identity spoofing/IDOR, plain text credential storage), significant architectural performance bottlenecks (synchronous gateway-to-service validation on every request with zero caching), dependency version fragmentation (unreleased/inconsistent Spring Boot 4.0.x vs 3.4.x artifacts), total absence of automated testing (100% empty test suites), and zero containerization or deployment automation.

---

## 2. Critical Issues 🔴

---

### [CRITICAL-1] Gateway Filter NullPointerException Crash on Unauthenticated Requests & CORS Preflight
* **Severity:** 🔴 CRITICAL
* **File:** `gateway/src/main/java/com/fitness/gateway/KeycloakUserSyncFilter.java`
* **Location:** `KeycloakUserSyncFilter.filter(ServerWebExchange exchange, WebFilterChain chain)` (Lines 24–30 and 60–77)
* **Current implementation:**
  ```java
  String token = exchange.getRequest().getHeaders().getFirst("Authorization");
  String userId = exchange.getRequest().getHeaders().getFirst("X-User-ID");
  RegisterRequest registerRequest = getUserDetails(token);

  if (userId == null) {
      userId = registerRequest.getKeycloakId();
  }
  ```
  And in `getUserDetails(String token)`:
  ```java
  String tokenWithoutBearer = token.replace("Bearer ", "").trim();
  ```
* **Problem:** If a request arrives without an `Authorization` header (such as public endpoints like `/actuator/health`, CORS preflight browser `OPTIONS` requests, or unauthenticated requests), `token` is `null`. `getUserDetails(null)` throws a `NullPointerException` caught internally, returning `null`. Then, line 29 executes `registerRequest.getKeycloakId()` on a `null` reference, throwing an unhandled `NullPointerException` that crashes the reactive filter chain with an HTTP 500.
* **Recommended fix:** Check if `token` is present and starts with `"Bearer "` before parsing:
  ```java
  if (token == null || !token.startsWith("Bearer ")) {
      return chain.filter(exchange);
  }
  RegisterRequest registerRequest = getUserDetails(token);
  if (registerRequest == null) {
      return chain.filter(exchange);
  }
  ```
* **Why it matters:** Every single CORS preflight `OPTIONS` request sent by browsers and every unauthenticated request to permitted endpoints will crash with an HTTP 500 error, breaking frontend-backend communication.

---

### [CRITICAL-2] Plaintext Password Exposure in API Responses
* **Severity:** 🔴 CRITICAL
* **File:** `userservice/src/main/java/com/fitness/userservice/dto/UserResponse.java` and `userservice/src/main/java/com/fitness/userservice/service/UserService.java`
* **Location:** `UserResponse.java` (Line 12) & `UserService.java` (Lines 27, 47, 69)
* **Current implementation:**
  ```java
  // UserResponse.java
  private String password;

  // UserService.java
  userResponse.setPassword(existingUser.getPassword());
  // and
  userResponse.setPassword(savedUser.getPassword());
  // and
  userResponse.setPassword(user.getPassword());
  ```
* **Problem:** The `UserResponse` DTO contains a `password` field, and `UserService` explicitly populates it from the database entity and returns it across all user-facing endpoints (`/api/users/{userId}` and `/api/users/register`).
* **Recommended fix:** Remove `private String password;` entirely from `UserResponse.java` and delete all corresponding setters in `UserService.java`.
* **Why it matters:** Returning user passwords (even dummy passwords) in API responses violates fundamental security standards (OWASP Top 10 - Cryptographic Failures & Sensitive Data Exposure).

---

### [CRITICAL-3] Unauthenticated Client-Supplied `X-User-ID` Header Spoofing & IDOR
* **Severity:** 🔴 CRITICAL
* **File:** `gateway/src/main/java/com/fitness/gateway/KeycloakUserSyncFilter.java`
* **Location:** Lines 25–30
* **Current implementation:**
  ```java
  String userId = exchange.getRequest().getHeaders().getFirst("X-User-ID");
  RegisterRequest registerRequest = getUserDetails(token);

  if (userId == null) {
      userId = registerRequest.getKeycloakId();
  }
  ```
* **Problem:** The gateway reads `X-User-ID` from incoming client headers first. If an authenticated attacker includes `X-User-ID: <victim_user_id>` in their request header alongside their own valid JWT, `userId` is NOT null. The gateway preserves the attacker-supplied `X-User-ID`, validates the victim ID, and forwards it to downstream services.
* **Recommended fix:** Never trust an incoming `X-User-ID` header from external clients. Always extract the verified subject claim directly from the validated JWT token:
  ```java
  String userId = registerRequest.getKeycloakId();
  ```
* **Why it matters:** Any authenticated user can impersonate any other user across downstream services, reading or modifying their private fitness activities and recommendations.

---

### [CRITICAL-4] Plaintext Password Storage and Insecure Static Dummy Password
* **Severity:** 🔴 CRITICAL
* **File:** `gateway/src/main/java/com/fitness/gateway/KeycloakUserSyncFilter.java` and `userservice/src/main/java/com/fitness/userservice/service/UserService.java`
* **Location:** `KeycloakUserSyncFilter.java` (Line 69) and `UserService.java` (Line 38)
* **Current implementation:**
  ```java
  // KeycloakUserSyncFilter.java
  registerRequest.setPassword("dummy@123123");

  // UserService.java
  user.setPassword(request.getPassword()); // Saved directly to PostgreSQL
  ```
* **Problem:** All users authenticated via Keycloak have their local database representation created with an identical, hardcoded plain-text password (`dummy@123123`). Furthermore, the database stores passwords in cleartext without any cryptographic hashing (BCrypt, Argon2, PBKDF2).
* **Recommended fix:** Since authentication is delegated to Keycloak (OAuth2/OIDC), `UserService` does not need to store passwords at all. Make `password` nullable or remove it from `User` entity, or generate a cryptographically random hashed salt if a database column constraint requires a value.
* **Why it matters:** Database compromise or leak immediately exposes all user records with shared static passwords, violating GDPR, HIPAA, and standard security compliance rules.

---

### [CRITICAL-5] Keycloak ID vs Database UUID Mismatch in User Profile Lookup
* **Severity:** 🔴 CRITICAL
* **File:** `userservice/src/main/java/com/fitness/userservice/service/UserService.java` and `userservice/src/main/java/com/fitness/userservice/controller/UserController.java`
* **Location:** `UserService.getUserProfile(String userId)` (Line 58)
* **Current implementation:**
  ```java
  public UserResponse getUserProfile(String userId) {
      User user = repository.findById(userId)
              .orElseThrow(()-> new RuntimeException("User not found with this id "));
  ...
  ```
  Whereas validation uses:
  ```java
  public Boolean existByUserId(String userId) {
      return repository.existsByKeycloakId(userId);
  }
  ```
* **Problem:** Across the gateway, frontend, and downstream microservices, the user identifier passed is the Keycloak `sub` claim (stored as `keycloakId` in PostgreSQL). However, `getUserProfile` calls `repository.findById(userId)`, querying the internal primary key UUID (`id`), NOT `keycloakId`. Passing a Keycloak ID to `/api/users/{userId}` causes a guaranteed `RuntimeException: User not found with this id`.
* **Recommended fix:** Query by `keycloakId`:
  ```java
  public UserResponse getUserProfile(String keycloakId) {
      User user = repository.findByKeycloakId(keycloakId)
              .orElseThrow(() -> new UserNotFoundException("User not found with keycloakId: " + keycloakId));
      return mapToResponse(user);
  }
  ```
  And add `Optional<User> findByKeycloakId(String keycloakId);` to `UserRepository.java`.
* **Why it matters:** Any call to retrieve user profile data using standard Keycloak identities fails completely.

---

## 3. High Priority Issues 🟠

---

### [HIGH-1] Extreme Gateway Bottleneck: Synchronous Inter-Service HTTP Call on Every Request
* **Severity:** 🟠 HIGH
* **File:** `gateway/src/main/java/com/fitness/gateway/KeycloakUserSyncFilter.java`
* **Location:** `KeycloakUserSyncFilter.java` (Lines 34–49)
* **Current implementation:**
  ```java
  return userService.validateUser(userId)
          .flatMap(exist -> {
              if (!exist) {
                  return userService.registerUser(registerRequest).then(Mono.empty());
              } else {
                  log.info("User already exist, Skipping sync.");
                  return Mono.empty();
              }
          })
  ```
* **Problem:** On **every single HTTP request** passing through the gateway, the gateway executes a synchronous HTTP call to `userservice` (`/api/users/{userId}/validate`) to check if the user exists in PostgreSQL. There is no cache layer (Caffeine, Redis).
* **Recommended fix:** Implement an in-memory TTL cache (e.g., Caffeine Cache) or Redis cache at the gateway. Once a `userId` is validated, cache the result for 1–24 hours so that 99.9% of gateway requests proceed without inter-service latency.
* **Why it matters:** Multiplies latency on every single API call, turns `userservice` into a single point of failure that can crash the entire system under moderate load, and negates the benefits of reactive gateway throughput.

---

### [HIGH-2] Blocking WebClient Calls in Worker & Messaging Threads Without Timeouts
* **Severity:** 🟠 HIGH
* **File:** `activityservice/src/main/java/com/fitness/activityservice/sevice/UserValidationService.java` and `aiservice/src/main/java/com/fitness/aiservice/service/GeminiService.java`
* **Location:** `UserValidationService.validateUser` (Line 22) and `GeminiService.getAnswer` (Line 38)
* **Current implementation:**
  ```java
  // UserValidationService.java
  return userServiceClient.get().uri("/api/users/{userId}/validate",userId)
          .retrieve()
          .bodyToMono(Boolean.class)
          .block();

  // GeminiService.java
  String response = webClient.post()
          .uri(geminiApiUrl+geminiApiKey)
          .bodyValue(requestBody)
          .retrieve()
          .bodyToMono(String.class)
          .block();
  ```
* **Problem:** Calling `.block()` without a configured response/connection timeout means that if `userservice` or Google's Gemini API experiences high latency or hangs, the calling thread blocks indefinitely.
* **Recommended fix:** Configure explicit HTTP client timeouts on WebClient (e.g., connection timeout 3s, read timeout 10s) and append `.timeout(Duration.ofSeconds(10))` before `.block()`.
* **Why it matters:** Can lead to thread pool exhaustion, cascade failures across services, and stuck RabbitMQ listeners.

---

### [HIGH-3] Broken Object-Level Authorization (BOLA / IDOR) in Activity & AI Services
* **Severity:** 🟠 HIGH
* **File:** `activityservice/src/main/java/com/fitness/activityservice/controller/ActivityController.java` and `aiservice/src/main/java/com/fitness/aiservice/controller/RecommendationController.java`
* **Location:** `ActivityController.java` & `RecommendationController.java`
* **Current implementation:**
  ```java
  // ActivityController.java
  @PostMapping
  public ResponseEntity<ActivityResponse> trackActivity(@RequestBody ActivityRequest request){
      return ResponseEntity.ok(activityService.trackActivity(request));
  }
  @GetMapping("/{activityId}")
  public ResponseEntity<ActivityResponse> getUserActivityById(@PathVariable String activityId){
      return ResponseEntity.ok(activityService.getActivityById(activityId));
  }

  // RecommendationController.java
  @GetMapping("/user/{userId}")
  public ResponseEntity<List<Recommendation>> getUserRecommendation(@PathVariable String userId) { ... }
  ```
* **Problem:**
  1. In `trackActivity`, the user ID is taken from the request body (`request.getUserId()`) rather than the authenticated header (`X-User-ID`). Any user can record activities attributed to any other user.
  2. In `getUserActivityById`, any user can view any other user's activity details by providing their MongoDB `activityId`.
  3. In `getUserRecommendation`, recommendations are fetched by path variable `userId` with zero verification against the caller's identity.
* **Recommended fix:** Validate that the target resource belongs to `@RequestHeader("X-User-ID") String authUserId`. In `trackActivity`, enforce `request.setUserId(authUserId);`.
* **Why it matters:** Complete breach of tenant isolation and user data privacy.

---

### [HIGH-4] Hardcoded AWS RDS Hostname and Database Credentials in Source Control
* **Severity:** 🟠 HIGH
* **File:** `configserver/src/main/resources/config/user-service.yml`
* **Location:** Lines 8–11
* **Current implementation:**
  ```yaml
  spring:
    datasource:
  #    url : jdbc:postgresql://fitness-user-db.col6ywkuoevc.us-east-1.rds.amazonaws.com/fitness_user_db
      url: ${JDBC_DATABASE_URL}
      username: postgres
      password: root
  ```
* **Problem:** Real AWS RDS endpoint infrastructure is committed to Git history. Furthermore, hardcoded passwords (`root`) and non-fallback environment variables are present. If `JDBC_DATABASE_URL` is omitted, the service fails on startup.
* **Recommended fix:** Remove AWS infrastructure comments from source control. Provide safe local defaults for local development:
  ```yaml
  url: ${JDBC_DATABASE_URL:jdbc:postgresql://localhost:5432/fitness_user_db}
  username: ${DB_USERNAME:postgres}
  password: ${DB_PASSWORD:postgres}
  ```
* **Why it matters:** Exposes cloud infrastructure details and breaks developer startup if `JDBC_DATABASE_URL` is not explicitly exported in the local shell.

---

### [HIGH-5] Total Absence of Automated Testing
* **Severity:** 🟠 HIGH
* **File:** All `*ApplicationTests.java` across all 5 microservices
* **Location:**
  - `gateway/src/test/java/.../GatewayApplicationTests.java`
  - `userservice/src/test/java/.../UserserviceApplicationTests.java`
  - `activityservice/src/test/java/.../ActivityserviceApplicationTests.java`
  - `aiservice/src/test/java/.../AiserviceApplicationTests.java`
  - `configserver/src/test/java/.../ConfigserverApplicationTests.java`
* **Current implementation:** Every single test file contains solely an empty `void contextLoads() {}`. Frontend contains zero test configuration (no Vitest or Jest setup).
* **Problem:** Zero unit, integration, or contract tests exist.
* **Recommended fix:** Implement unit tests for services (`UserServiceTest`, `ActivityServiceTest`, `ActivityAiServiceTest`), slice tests for controllers (`@WebMvcTest`), and integration tests using `@SpringBootTest` and Testcontainers for PostgreSQL, MongoDB, and RabbitMQ.
* **Why it matters:** Any refactoring or dependency upgrade carries near-100% risk of undetected regression bugs reaching deployment.

---

### [HIGH-6] Fragile AI Markdown Stripping and Per-Message `ObjectMapper` Instantiation
* **Severity:** 🟠 HIGH
* **File:** `aiservice/src/main/java/com/fitness/aiservice/service/ActivityAiService.java`
* **Location:** Lines 34, 44–46
* **Current implementation:**
  ```java
  ObjectMapper mapper = new ObjectMapper();
  ...
  String jsonContent = textNode.asText()
          .replaceAll("```json\\n","")
          .replaceAll("\\n```", "")
          .trim();
  ```
* **Problem:**
  1. `new ObjectMapper()` is created inside the message handler on every message instead of injecting a singleton Spring Bean.
  2. The string replace looks strictly for Unix newline `\n`. If Gemini returns Windows CRLF `\r\n`, trailing whitespace, or standard ````json ```` on new lines, the replace fails, throwing a Jackson parsing error and falling back to default dummy recommendations.
* **Recommended fix:** Inject `ObjectMapper` via constructor. Use a robust regex pattern:
  ```java
  Pattern pattern = Pattern.compile("(?s)```(?:json)?\\s*(.*?)\\s*```");
  ```
* **Why it matters:** Wastes CPU/memory allocating JSON mappers, and causes Gemini AI responses to silently fail parsing and produce generic fallback text.

---

## 4. Medium Priority Issues 🟡

---

### [MEDIUM-1] Database Missing Indexes on Queried Columns
* **Severity:** 🟡 MEDIUM
* **File:** `userservice/.../User.java`, `activityservice/.../Activity.java`, `aiservice/.../Recommendation.java`
* **Location:** User `keycloakId`, Activity `userId`, Recommendation `userId` and `activityId`
* **Current implementation:** Fields are plain strings without index specifications.
* **Problem:** Every single query searches by these columns (`existsByKeycloakId`, `getByUserId`, `findByActivityId`), but none have database indexes.
* **Recommended fix:**
  - In `User.java`: `@Column(unique = true, nullable = false) private String keycloakId;` (or create a unique index via DDL migration).
  - In `Activity.java`: `@Indexed private String userId;`
  - In `Recommendation.java`: `@Indexed private String userId;` and `@Indexed(unique = true) private String activityId;`
* **Why it matters:** As table sizes grow, MongoDB and PostgreSQL perform slow sequential scans instead of indexed lookups.

---

### [MEDIUM-2] Frontend Bypasses Centralized Axios Instance in `ActivityDetail.jsx`
* **Severity:** 🟡 MEDIUM
* **File:** `fitness-app-frontend/src/components/ActivityDetail.jsx` and `fitness-app-frontend/src/services/api.js`
* **Location:** Lines 14, 49–54
* **Current implementation:**
  ```javascript
  import axios from 'axios';
  ...
  const activityResponse = await axios.get(`http://localhost:8080/api/activities/${id}`, {
    headers: {
      'Authorization': `Bearer ${token}`,
      'X-User-ID': userId,
    },
  });
  ```
* **Problem:** Bypasses `api.js` which already has interceptors for auth headers and a base URL. It hardcodes `http://localhost:8080` directly in the component.
* **Recommended fix:** Add `export const getActivityById = (id) => api.get('/activities/' + id);` into `api.js` and consume it in `ActivityDetail.jsx`.
* **Why it matters:** Violates DRY, breaks environment variable overrides, and causes maintenance headaches when API URLs change.

---

### [MEDIUM-3] Hardcoded API URLs in Frontend Configuration
* **Severity:** 🟡 MEDIUM
* **File:** `fitness-app-frontend/src/authConfig.js` and `fitness-app-frontend/src/services/api.js`
* **Location:** `authConfig.js` (Lines 3–5) and `api.js` (Line 3)
* **Current implementation:**
  ```javascript
  // authConfig.js
  authorizationEndpoint: 'http://localhost:8181/realms/fitness-oauth2/protocol/openid-connect/auth',
  tokenEndpoint: 'http://localhost:8181/realms/fitness-oauth2/protocol/openid-connect/token',
  redirectUri: 'http://localhost:5173',

  // api.js
  const API_URL = 'http://localhost:8080/api';
  ```
* **Problem:** No environment variables (`import.meta.env.VITE_*`) are used. The frontend cannot be deployed to any staging or production domain without code changes.
* **Recommended fix:** Use Vite environment variables:
  ```javascript
  const API_URL = import.meta.env.VITE_API_URL || 'http://localhost:8080/api';
  ```
* **Why it matters:** Essential for 12-factor application configuration and multi-environment deployments.

---

### [MEDIUM-4] Unsafe LocalStorage Parsing in Redux Auth Slice
* **Severity:** 🟡 MEDIUM
* **File:** `fitness-app-frontend/src/store/authSlice.js`
* **Location:** Lines 6, 14, 18
* **Current implementation:**
  ```javascript
  user: JSON.parse(localStorage.getItem('user')) || null,
  ...
  state.userId = action.payload.user.sub;
  ```
* **Problem:**
  1. `JSON.parse` will throw an unhandled `SyntaxError` if `localStorage.getItem('user')` contains corrupted text or the string `"undefined"`, crashing the entire React app on initialization.
  2. If `action.payload.user` is null/undefined when `setCredentials` is dispatched, accessing `.sub` throws a `TypeError`.
* **Recommended fix:** Wrap `JSON.parse` in a safe helper (`try / catch`), and use optional chaining `action.payload.user?.sub`.
* **Why it matters:** Prevents white-screen application crashes for users with stale local storage.

---

### [MEDIUM-5] Inconsistent and Non-Existent Dependency Versions in POMs
* **Severity:** 🟡 MEDIUM
* **File:** `eureka/pom.xml`, `configserver/pom.xml`, `gateway/pom.xml`, `userservice/pom.xml`
* **Location:** Parent POM versions across modules
* **Current implementation:**
  - `gateway`: Spring Boot `3.4.3`, Spring Cloud `2024.0.0`
  - `activityservice`: Spring Boot `4.0.4`, Spring Cloud `2025.1.1`
  - `userservice`: Spring Boot `4.0.4`, Spring Cloud `2025.1.1`
  - `eureka`: Spring Boot `4.0.5`, Spring Cloud `2025.1.1`
  - `configserver`: Spring Boot `4.0.5`, Spring Cloud `2025.1.1`
  - `aiservice`: Spring Boot `4.0.5`, Spring Cloud `2025.1.1`
* **Problem:** Spring Boot 4.0.x is not a released production version (currently 3.4.x is the latest stable line). Having mismatched parent versions (3.4.3 vs 4.0.4 vs 4.0.5) across sibling microservices introduces incompatible Spring Cloud dependencies and class loading discrepancies.
* **Recommended fix:** Standardize all services on a single stable version, e.g., Spring Boot `3.4.3` and Spring Cloud `2024.0.0` (or the corresponding stable BOM).
* **Why it matters:** Dependency harmonization ensures predictable builds and eliminates version conflicts.

---

### [MEDIUM-6] Conflicting Reactive and Servlet Dependencies in `aiservice` and `activityservice`
* **Severity:** 🟡 MEDIUM
* **File:** `aiservice/pom.xml` and `activityservice/pom.xml`
* **Location:** Dependencies section
* **Current implementation:**
  In `aiservice/pom.xml`:
  - Includes both `spring-boot-starter-webmvc` and `spring-boot-starter-webflux`
  - Includes both `spring-boot-starter-data-mongodb-reactive` and synchronous `spring-boot-starter-data-mongodb-test`
* **Problem:** Mixing WebMVC (Tomcat) and WebFlux (Netty) starters in the same application causes Spring Boot auto-configuration to default to WebMVC while carrying the entire reactive server classpath, which is dead weight. Furthermore, `aiservice` uses blocking repository interfaces (`MongoRepository`, not `ReactiveMongoRepository`).
* **Recommended fix:** Clean up `aiservice/pom.xml` to use standard `spring-boot-starter-web` and `spring-boot-starter-data-mongodb`. Only include `spring-webflux` if using `WebClient`.
* **Why it matters:** Reduces JAR bundle size, eliminates startup ambiguity, and simplifies runtime diagnostics.

---

### [MEDIUM-7] Missing DTO Input Validation and HTTP Status Codes in Controllers
* **Severity:** 🟡 MEDIUM
* **File:** `activityservice/.../ActivityController.java`, `activityservice/.../ActivityRequest.java`, `userservice/.../UserController.java`
* **Location:** Controllers and Request DTOs
* **Current implementation:**
  - `ActivityController.trackActivity` lacks `@Valid` annotation.
  - `ActivityRequest` fields have no validation constraints (`@NotNull`, `@Min(1)`, `@Positive`). A user can submit negative duration or negative calories.
  - Creation endpoints return `200 OK` rather than `201 Created`.
* **Recommended fix:** Add Jakarta validation annotations (`@NotNull`, `@Positive`, `@PastOrPresent`) on `ActivityRequest`. Add `@Valid` to controller method parameters. Return `ResponseEntity.status(HttpStatus.CREATED).body(...)`.
* **Why it matters:** Enforces data integrity before business logic executes and adheres to REST standards.

---

### [MEDIUM-8] Hibernate `ddl-auto: update` Enabled in Configuration Server
* **Severity:** 🟡 MEDIUM
* **File:** `configserver/src/main/resources/config/user-service.yml`
* **Location:** Line 18
* **Current implementation:**
  ```yaml
  jpa:
    hibernate:
      ddl-auto: update
  ```
* **Problem:** Using `ddl-auto: update` automatically alters database tables on application startup.
* **Recommended fix:** In production, set `ddl-auto: validate` or `none` and use a version-controlled schema migration tool such as Flyway or Liquibase.
* **Why it matters:** `ddl-auto: update` can lock tables, alter column types unpredictably, or fail silently during multi-instance rolling deployments.

---

### [MEDIUM-9] Missing Global Exception Handlers (`@RestControllerAdvice`)
* **Severity:** 🟡 MEDIUM
* **File:** All services (`userservice`, `activityservice`, `aiservice`)
* **Location:** Missing package `exception` / handler classes
* **Current implementation:** Services throw generic `RuntimeException` (e.g. `new RuntimeException("Activity not found with id: " + activityId)`).
* **Problem:** Without a `@RestControllerAdvice`, uncaught runtime exceptions return default Spring HTTP 500 error responses with internal error messages or traces, rather than proper HTTP 404 (Not Found) or 400 (Bad Request) with a standardized error schema.
* **Recommended fix:** Add a `@RestControllerAdvice` class in each microservice defining `@ExceptionHandler` for `ResourceNotFoundException`, `MethodArgumentNotValidException`, and general exceptions, returning a consistent JSON body (`timestamp`, `status`, `error`, `message`, `path`).
* **Why it matters:** Clean, consistent API contract for frontend error handling and prevents internal stack leakage.

---

## 5. Low Priority / Cleanup 🟢

---

### [LOW-1] Duplicate Dependencies in POM Files
* **Severity:** 🟢 LOW
* **File:** `configserver/pom.xml` and `userservice/pom.xml`
* **Location:** Lines 34–37 and 44–47 in `configserver`, Lines 69–79 in `userservice`
* **Current implementation:**
  - In `configserver/pom.xml`, `spring-cloud-config-server` is declared twice.
  - In `userservice/pom.xml`, `jakarta.persistence-api` and `hibernate-core` are explicitly declared even though `spring-boot-starter-data-jpa` imports both transitively.
* **Problem:** Redundant POM declarations create noise and potential dependency confusion.
* **Recommended fix:** Remove duplicate dependency blocks.
* **Why it matters:** Cleaner, leaner build descriptors.

---

### [LOW-2] Use of `e.printStackTrace()` Instead of SLF4J Logger
* **Severity:** 🟢 LOW
* **File:** `gateway/.../KeycloakUserSyncFilter.java` and `aiservice/.../ActivityAiService.java`
* **Location:** Catch blocks
* **Current implementation:** `e.printStackTrace();`
* **Problem:** Bypasses log aggregators, log formatters, and log levels.
* **Recommended fix:** Replace with `log.error("Error occurred while parsing token/AI response: {}", e.getMessage(), e);`.
* **Why it matters:** Proper observability and centralized log streaming (ELK, CloudWatch, Datadog).

---

### [LOW-3] Field Injection via `@Autowired` in Controllers and Services
* **Severity:** 🟢 LOW
* **File:** `userservice/.../UserController.java` and `userservice/.../UserService.java`
* **Location:** Field declarations
* **Current implementation:** `@Autowired private UserService userService;`
* **Problem:** Field injection prevents immutability (`final`), complicates unit testing without Spring context, and is discouraged in modern Spring.
* **Recommended fix:** Use constructor injection via Lombok `@RequiredArgsConstructor` with `private final`.
* **Why it matters:** Better testability, cleaner code, avoids circular dependency masking.

---

### [LOW-4] Dead/Unused Methods in Repositories
* **Severity:** 🟢 LOW
* **File:** `activityservice/.../ActivityRepository.java`
* **Location:** Line 12
* **Current implementation:** `List<Activity> getById(String id);`
* **Problem:** Unused method that returns a `List` for an `id` query (which is a unique primary key already covered by `findById(String id)`).
* **Recommended fix:** Remove `List<Activity> getById(String id);`.
* **Why it matters:** Eliminates dead code and potential developer confusion.

---

### [LOW-5] Typos in User Fallback Messages
* **Severity:** 🟢 LOW
* **File:** `aiservice/.../ActivityAiService.java`
* **Location:** Line 127
* **Current implementation:** `"No spefic improvments provided "`
* **Problem:** Typos (`spefic` -> `specific`, `improvments` -> `improvements`) with trailing whitespace.
* **Recommended fix:** Change to `"No specific improvements provided"`.
* **Why it matters:** Professionalism in client-facing data.

---

## 6. Naming Audit

| Current | Recommended | File | Reason |
| :--- | :--- | :--- | :--- |
| `sevice` (folder & package) | `service` | `activityservice/.../sevice` | Typo in package and directory name (`sevice` instead of `service`). |
| `Repository` (folder & package) | `repository` | `activityservice/.../Repository` | Package and directory names in Java must follow lowercase convention. |
| `mongoconfig.java` / `class mongoconfig` | `MongoConfig.java` / `class MongoConfig` | `mongoconfig.java` in `activityservice` & `aiservice` | Violates Java PascalCase naming convention for classes. |
| `com.server.eureka` | `com.fitness.eureka` | `EurekaApplication.java` & `eureka/pom.xml` | Inconsistent base package groupId across microservices (`com.server` vs `com.fitness`). |
| `getByUserId(String userId)` | `findByUserId(String userId)` | `ActivityRepository.java` | Standard Spring Data convention uses `findBy*`. |
| `existsByKeycloakId(String userId)` | `existsByKeycloakId(String keycloakId)` | `UserRepository.java` | Parameter name `userId` is misleading; it queries the `keycloakId` column. |
| `existByUserId(String userId)` | `existsByKeycloakId(String keycloakId)` | `UserService.java` | Grammatical error (`exist` vs `exists`) and vague name (`userId` vs `keycloakId`). |
| `getUserRecommendation(...)` | `getUserRecommendations(...)` | `RecommendationController.java` | Method name is singular, but it returns a `List<Recommendation>` (plural). |
| `getUserActivityById(...)` | `getActivityById(...)` | `ActivityController.java` | Controller method delegates directly to `activityService.getActivityById(activityId)`. Name implies user-scoped filtering which does not exist. |
| `getAnswer(String question)` | `generateRecommendationPrompt(String prompt)` | `GeminiService.java` | `getAnswer(question)` implies an interactive chatbot rather than an LLM prompt evaluation. |
| `ActivityType.java` (in `dto/`) | `ActivityType.java` (in `model/`) | `aiservice/.../dto/ActivityType.java` | Domain enum is located in `dto` in `aiservice`, but in `model` in `activityservice`. |
| `getActivityDetail(id)` | `getActivityRecommendations(id)` | `fitness-app-frontend/src/services/api.js` | Misleading frontend function name; it queries `/recommendations/activity/${id}` (AI recommendations), not activity details. |

---

## 7. Architecture Review

### What Architecture the Project Currently Uses
The system uses a **decentralized microservices architecture**:
- **API Gateway (`gateway`)**: Single entry point handling routing, reactive Spring Cloud Gateway filters, OAuth2 JWT token validation, and CORS.
- **Service Discovery (`eureka`)**: Netflix Eureka server for dynamic service registry and client-side load balancing.
- **Centralized Configuration (`configserver`)**: Spring Cloud Config Server serving configuration files from native classpath.
- **User Service (`userservice`)**: RDBMS-backed (PostgreSQL + Spring Data JPA) domain service managing user identity synchronization.
- **Activity Service (`activityservice`)**: Document-backed (MongoDB) domain service for logging and querying fitness activities, producing RabbitMQ messages.
- **AI Recommendation Service (`aiservice`)**: Asynchronous event consumer (RabbitMQ) that takes activity events, requests analysis from Google Gemini via REST, and stores recommendations in MongoDB.
- **Frontend (`fitness-app-frontend`)**: React 19 SPA with Material UI, Redux Toolkit, and OAuth2 PKCE.

### What is Good
1. **Clear Asynchronous Decoupling for AI Processing**: Offloading slow LLM requests (2–5 seconds) to RabbitMQ keeps the activity tracking endpoint fast and non-blocking for end users.
2. **Standard Gateway Routing Pattern**: API Gateway centralizes client routing (`/api/users/**`, `/api/activities/**`, `/api/recommendations/**`), keeping downstream service topology hidden from the public client.
3. **Frontend Design System and Aesthetic**: The frontend implementation has high visual polish with dark mode, consistent CSS custom properties, glassmorphism, responsive navigation, and smooth animations.

### What is Problematic
1. **Synchronous User Existence Check at Gateway**: Adding an HTTP round-trip to `userservice` inside a gateway filter on every single request violates microservice isolation and degrades system throughput.
2. **Double Validation**: When an activity is tracked, the Gateway already validates the user, and then `ActivityService` immediately calls `UserService` again over HTTP.
3. **No Service-to-Service Security**: Downstream services have no security configured. If someone accesses port 8081, 8082, or 8083 directly, all endpoints are open without authentication.

### What Should NOT Be Changed
- Do **not** rewrite the microservices into a monolith.
- Do **not** remove RabbitMQ in favor of synchronous REST calls to the AI service.
- Do **not** replace the Vite + React + MUI frontend stack.
- Do **not** alter the Spring Cloud Gateway + Eureka routing foundation.

### What Should Be Improved
- Add an in-memory Caffeine cache at the Gateway for verified user IDs to eliminate the per-request HTTP check.
- Replace the direct HTTP user validation call in `ActivityService` with trust in the Gateway's authenticated headers or lightweight token verification.
- Introduce a Dead Letter Queue (DLQ) in RabbitMQ for failed AI processing events.

---

## 8. Security Audit

| Vulnerability | Severity | Location | Risk |
| :--- | :---: | :--- | :--- |
| **Plaintext Password Leak in API** | 🔴 CRITICAL | `userservice/.../UserResponse.java` & `UserService.java` | The user password is exposed in API JSON responses across all user endpoints. |
| **`X-User-ID` Header Spoofing (BOLA/IDOR)** | 🔴 CRITICAL | `gateway/.../KeycloakUserSyncFilter.java` | Clients can supply arbitrary `X-User-ID` headers to impersonate any user. |
| **Plaintext Password Storage in DB** | 🔴 CRITICAL | `userservice/.../UserService.java` | Passwords stored without hashing algorithms (BCrypt/Argon2). |
| **Static Shared Password for Synced Users** | 🔴 CRITICAL | `gateway/.../KeycloakUserSyncFilter.java` | All users synced via Keycloak receive a static password `dummy@123123`. |
| **Unauthenticated Downstream Microservices** | 🟠 HIGH | `userservice`, `activityservice`, `aiservice` | Backend services lack Spring Security. Direct internal port calls bypass auth. |
| **Missing Object Authorization in Activity Service** | 🟠 HIGH | `activityservice/.../ActivityController.java` | Any user can view or create activities belonging to other users. |
| **Missing Object Authorization in AI Service** | 🟠 HIGH | `aiservice/.../RecommendationController.java` | Any user can view recommendations of any other user via path variables. |
| **Hardcoded Secrets & Cloud Endpoint in Repo** | 🟠 HIGH | `configserver/.../user-service.yml` | AWS RDS endpoint and DB credentials committed in plain text. |
| **Unverified JWT Parsing in Filter** | 🟡 MEDIUM | `gateway/.../KeycloakUserSyncFilter.java` | JWT claims are extracted before signature validation occurs. |

---

## 9. Performance Audit

1. **Per-Request Gateway Inter-Service Validation**:
   - *Evidence:* `KeycloakUserSyncFilter.java` (Line 34). Every single request routed through the gateway initiates a synchronous HTTP call to `userservice`. At 1,000 req/sec, `userservice` receives 1,000 extra validation requests.
   - *Impact:* Severe latency penalty (adds 20–80ms per request) and high risk of cascading failure.
2. **Redundant User Validation in Activity Service**:
   - *Evidence:* `ActivityService.java` (Line 33). `ActivityService.trackActivity` makes another blocking HTTP call via `UserValidationService.validateUser(userId)`.
   - *Impact:* Creating an activity requires two separate validation calls to `userservice` (one by Gateway, one by ActivityService).
3. **Missing Database Indexes**:
   - *Evidence:* `users.keycloak_id`, `activities.user_id`, `recommendations.user_id`, `recommendations.activity_id` are unindexed.
   - *Impact:* MongoDB and PostgreSQL query times degrade linearly as records increase.
4. **Heavy `ObjectMapper` Instantiation in Loop**:
   - *Evidence:* `ActivityAiService.java` (Line 34). `ObjectMapper mapper = new ObjectMapper();` inside `processAiResponse`.
   - *Impact:* Unnecessary garbage collection churn and memory consumption.
5. **Unbounded Queries Without Pagination**:
   - *Evidence:* `activityRepository.getByUserId(userId)` and `recommendationRepository.findByUserId(userId)`.
   - *Impact:* If an active user logs 1,000 workouts, all records and recommendation documents are loaded into heap memory in a single fetch.

---

## 10. Testing Audit

### What is Currently Tested
- **Nothing.** All 5 backend microservices have only the generated Spring Boot initializr test class with an empty `contextLoads()` method.
- The frontend has no test framework (no Vitest, Jest, or Cypress) and zero test specs.

### What is Missing
- **Unit Tests:**
  - `UserService`: User registration flow, duplicate email checking, profile retrieval.
  - `ActivityService`: Activity creation, event publishing, response mapping.
  - `ActivityAiService`: Prompt generation, markdown stripping, JSON response parsing, fallback handling.
  - `KeycloakUserSyncFilter`: Valid token handling, missing token handling, malformed token handling.
- **Integration Tests:**
  - Database repository tests for MongoDB and PostgreSQL.
  - RabbitMQ listener and producer tests.
  - Security configuration and CORS tests.
- **Contract / Mock Tests:**
  - MockWebClient tests for inter-service communication and Gemini API calls.

### Highest-Risk Untested Areas
1. `KeycloakUserSyncFilter` (the entire gateway authentication flow).
2. `ActivityAiService.processAiResponse` (AI response parsing and error fallbacks).
3. RabbitMQ message serialization and deserialization between `activityservice` and `aiservice`.

---

## 11. Documentation Audit

1. **No Root `README.md`**: The repository root completely lacks a `README.md`. A new engineer cloning the repository has zero documentation on architecture, prerequisites, or run sequence.
2. **Meaningless Sub-Service READMEs**: `userservice/README.md` contains only `# fitnessApp`. All other services contain only standard Spring Initializr `HELP.md` files.
3. **No Local Setup / Run Guide**: No instructions exist for configuring Keycloak (realm name `fitness-oauth2`, client `oauth2-pkce-client`, roles), creating databases, or starting RabbitMQ exchanges.
4. **Missing Environment Variable Documentation**: The required environment variables (`JDBC_DATABASE_URL`, `GEMINI_API_URL`, `GEMINI_API_KEY`) are not documented in any `.env.example` file.
5. **No API Documentation**: No Swagger / OpenAPI (Springdoc) annotations or documentation endpoints exist across any of the services.

---

## 12. Repository Cleanup

The following files and directories should be cleaned up or added to `.gitignore`:

1. **`userservice/userservice.iml`**: Committed IntelliJ module file. Must be deleted from Git.
2. **Subdirectory `.idea/` folders**: IDE metadata directories inside submodules should be ignored by the root `.gitignore`.
3. **Root `.gitignore` is incomplete**:
   - Current root `.gitignore` has only 1 line: `.idea/`.
   - Must be updated to ignore `target/`, `node_modules/`, `*.iml`, `.DS_Store`, `.env`, and build artifacts across all submodules.
4. **Clean up default `HELP.md` files**:
   - `eureka/HELP.md`
   - `configserver/HELP.md`
   - `gateway/HELP.md`
   - `userservice/HELP.md`
   - `activityservice/HELP.md`
   - `aiservice/HELP.md`
   Replace them or consolidate into meaningful service documentation.

---

## 13. PRIORITIZED FIX PLAN

### Phase 1 — Must Fix (Critical Bugs & Security)
1. **Fix Gateway NPE on unauthenticated and CORS preflight requests**
   - File: `gateway/src/main/java/com/fitness/gateway/KeycloakUserSyncFilter.java`
2. **Prevent `X-User-ID` client header spoofing (enforce token-derived identity)**
   - File: `gateway/src/main/java/com/fitness/gateway/KeycloakUserSyncFilter.java`
3. **Remove plaintext password from `UserResponse` DTO and `UserService`**
   - Files: `userservice/src/main/java/com/fitness/userservice/dto/UserResponse.java`, `userservice/src/main/java/com/fitness/userservice/service/UserService.java`
4. **Fix user profile lookup mismatch (query by `keycloakId`, not database UUID)**
   - Files: `userservice/src/main/java/com/fitness/userservice/service/UserService.java`, `userservice/src/main/java/com/fitness/userservice/repository/UserRepository.java`
5. **Remove AWS RDS endpoint from source control and provide environment fallbacks**
   - File: `configserver/src/main/resources/config/user-service.yml`

### Phase 2 — Should Fix (Reliability, Architecture & Performance)
1. **Add Caffeine/Redis cache to Gateway to eliminate synchronous DB check per request**
   - Files: `gateway/src/main/java/com/fitness/gateway/KeycloakUserSyncFilter.java`, `gateway/pom.xml`
2. **Standardize Spring Boot (3.4.x) and Spring Cloud dependency versions across all services**
   - Files: `pom.xml` across all 5 backend modules
3. **Add database indexes on `keycloakId`, `userId`, and `activityId`**
   - Files: `userservice/.../User.java`, `activityservice/.../Activity.java`, `aiservice/.../Recommendation.java`
4. **Inject singleton `ObjectMapper` and use robust regex for AI markdown parsing**
   - File: `aiservice/src/main/java/com/fitness/aiservice/service/ActivityAiService.java`
5. **Configure timeouts and non-blocking error handling on WebClient calls**
   - Files: `activityservice/.../UserValidationService.java`, `aiservice/.../GeminiService.java`
6. **Centralize frontend API calls and inject Vite environment variables**
   - Files: `fitness-app-frontend/src/components/ActivityDetail.jsx`, `fitness-app-frontend/src/services/api.js`, `fitness-app-frontend/src/authConfig.js`
7. **Add Global Exception Handlers (`@RestControllerAdvice`) to all services**
   - Files: New exception handler classes in `userservice`, `activityservice`, `aiservice`

### Phase 3 — Polish (Hygiene, Conventions & Docs)
1. **Fix package typo `sevice` -> `service` and folder capitalization `Repository` -> `repository`**
   - Files: Directory structure in `activityservice`
2. **Rename lowercase classes `mongoconfig` -> `MongoConfig`**
   - Files: `mongoconfig.java` in `activityservice` and `aiservice`
3. **Remove duplicate POM dependencies and delete `userservice.iml`**
   - Files: `configserver/pom.xml`, `userservice/pom.xml`, `userservice.iml`
4. **Create a comprehensive root `README.md` with architecture diagram and `docker-compose.yml`**
   - Files: `docker-compose.yml` (for Postgres, MongoDB, RabbitMQ, Keycloak), `README.md`
5. **Write baseline unit and slice tests for critical flows**
   - Files: `src/test/java/...` in all services

---

## 14. FINAL VERDICT

### 1. Is the project currently functional?
**Yes, conditionally.** If Keycloak, PostgreSQL, MongoDB, RabbitMQ, and Eureka are pre-configured and running, and the user logs in via the happy path, the end-to-end flow works: user syncing, logging workouts, RabbitMQ event dispatch, and Gemini AI recommendations. However, any unauthenticated request, preflight CORS request, or profile lookup request will fail due to bugs in the gateway and user service.

### 2. Is it production-ready?
**No.** It cannot be deployed to production in its current state due to critical security flaws (plaintext passwords, identity spoofing), unhandled NullPointerExceptions on unauthenticated gateway traffic, lack of environment variable parametrization, absence of database indexes, and zero automated test coverage.

### 3. What are the top 5 things I should fix?
1. **Fix the NullPointerException in `KeycloakUserSyncFilter`** to support preflight CORS and unauthenticated traffic.
2. **Remove the `password` field from `UserResponse`** to stop leaking passwords over HTTP.
3. **Extract `userId` strictly from the validated JWT token** instead of trusting client `X-User-ID` headers.
4. **Change `getUserProfile` to query by `keycloakId`** instead of database UUID.
5. **Cache user validations at the Gateway** (Caffeine Cache) to remove the massive per-request inter-service bottleneck.

### 4. What are the top 5 naming/clean-code improvements?
1. Rename directory/package `activityservice/.../sevice` to `service`.
2. Rename directory/package `activityservice/.../Repository` to `repository`.
3. Rename class and file `mongoconfig.java` to `MongoConfig.java` in both `activityservice` and `aiservice`.
4. Inject a singleton `ObjectMapper` in `ActivityAiService` instead of calling `new ObjectMapper()` on every message.
5. Replace `e.printStackTrace()` with SLF4J `log.error(...)` across all catch blocks.

### 5. Are there any security concerns?
**Yes, severe concerns:**
- Plaintext password returned in `UserResponse`.
- Header spoofing allowing arbitrary user impersonation via `X-User-ID`.
- Plaintext password storage in PostgreSQL without hashing.
- Static shared dummy password (`dummy@123123`) assigned to all synced users.
- Backend services listening on internal ports have zero authentication or authorization checks.
- Real AWS RDS hostname committed in `user-service.yml`.

### 6. Are there any architectural problems?
**Yes:**
- Synchronous HTTP call from the API Gateway to `userservice` on every single request without caching.
- Double-validation where `activityservice` also synchronously blocks on `userservice`.
- Lack of a Dead Letter Queue (DLQ) for failed Gemini AI event processing in RabbitMQ.

### 7. Are there any obvious bugs?
**Yes:**
- **Gateway Crash:** `KeycloakUserSyncFilter` throws an unhandled NPE when `Authorization` header is missing.
- **User Profile 404/500:** `getUserProfile(userId)` looks up by database UUID instead of Keycloak ID, failing on every profile fetch.
- **Markdown Parse Failure:** `ActivityAiService` fails to parse JSON if Gemini returns CRLF (`\r\n`) or unconventional markdown fences.

### 8. Are there any unnecessary files/code?
**Yes:**
- `userservice/userservice.iml` (IDE file).
- `List<Activity> getById(String id)` in `ActivityRepository` (dead code).
- Duplicate dependency `spring-cloud-config-server` in `configserver/pom.xml`.
- Redundant dependencies `jakarta.persistence-api` and `hibernate-core` in `userservice/pom.xml`.
- 6 boilerplate `HELP.md` files generated by Spring Initializr.

### 9. What should I absolutely NOT change because it is already good?
- **Asynchronous event pipeline with RabbitMQ:** Publishing activity events to RabbitMQ and processing AI recommendations in the background is the exact right architectural pattern. Do not replace this with synchronous REST.
- **Frontend UI & Theme:** The React frontend layout, dark theme, styling tokens, and animations in `theme.js`, `index.css`, `Dashboard.jsx`, and `ActivityDetail.jsx` are well-crafted.
- **Microservice Domain Boundaries:** The separation of concerns between Gateway, Eureka, Config Server, User Service, Activity Service, and AI Service is clean and appropriate.

### 10. If I fixed everything you identified, approximately how much more polished would the project become?
**From 6/10 to 9.5/10.** Fixing the critical security issues, removing the gateway latency bottleneck, resolving the package/class naming defects, adding configuration parameterization, and introducing automated tests with Docker Compose will transform this codebase from an educational prototype into an enterprise-grade, production-ready microservices portfolio piece.
