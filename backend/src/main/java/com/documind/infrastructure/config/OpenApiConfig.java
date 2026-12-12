package com.documind.infrastructure.config;

import com.documind.controller.dto.chat.ChatStreamCitationsEvent;
import com.documind.controller.dto.chat.ChatStreamDoneEvent;
import com.documind.controller.dto.chat.ChatStreamErrorEvent;
import com.documind.controller.dto.chat.ChatStreamTokenEvent;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.converter.ResolvedSchema;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.BinarySchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Configuration
public class OpenApiConfig {

    public static final String BEARER_AUTH_SCHEME = "bearerAuth";
    public static final String PROBLEM_DETAIL_SCHEMA = "ProblemDetail";

    private static final String MEDIA_PROBLEM_JSON = "application/problem+json";
    private static final String MEDIA_EVENT_STREAM = "text/event-stream";
    private static final String MEDIA_OCTET_STREAM = "application/octet-stream";

    private static final String SSE_STREAM_EXAMPLE = """
        event: citations
        data: {"citations":[{"documentId":"11111111-1111-1111-1111-111111111111","docVersion":1,"fileName":"vn-hr-handbook-2026.pdf","pageNumber":4,"sectionHeading":"Annual Leave Policy","similarityScore":0.892,"excerpt":"Full-time employees receive 15 days of paid annual leave per calendar year.","presignedUrl":"/api/v1/documents/11111111-1111-1111-1111-111111111111/content?token=<signed-preview-token>#page=4"}],"rewrittenQuery":null}

        event: token
        data: {"delta":"According to the HR Handbook, "}

        event: token
        data: {"delta":"full-time employees receive 15 paid annual leave days per year."}

        event: done
        data: {"sessionId":"22222222-2222-2222-2222-222222222222","messageId":"33333333-3333-3333-3333-333333333333","abstained":false,"modelProvider":"groq","cacheHit":false,"cacheTier":"NONE","tokenUsage":{"promptTokens":640,"completionTokens":28,"totalTokens":668},"latencyMs":412,"ttftMs":185}

        event: error
        data: {"errorCode":"LLM_PROVIDER_UNAVAILABLE","message":"Upstream LLM provider temporarily unavailable","provider":"groq","retryable":true}
        """;

    @Bean
    public OpenAPI docuMindOpenApi() {
        return new OpenAPI()
            .components(new Components()
                .addSecuritySchemes(
                    BEARER_AUTH_SCHEME,
                    new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")
                        .description("Paste the JWT accessToken returned by POST /api/v1/auth/login (without the 'Bearer ' prefix).")
                ))
            .addSecurityItem(new SecurityRequirement().addList(BEARER_AUTH_SCHEME))
            .info(new Info()
                .title("DocuMind AI API")
                .version("v1.0.0")
                .description("""
                    Enterprise Intelligent Document & Knowledge Base Assistant powered by Hybrid RAG (pgvector HNSW + PostgreSQL FTS RRF), \
                    two-tier RBAC-scoped caching, and zero-hallucination deterministic refusal.

                    ### RBAC Roles
                    - `STANDARD_EMPLOYEE`: Reads `PUBLIC` and own-department `DEPARTMENT` documents.
                    - `DEPARTMENT_MANAGER`: Manages (`upload`, `replace`, `patch`, `delete`) and queries all access levels within own department (`PUBLIC`, `DEPARTMENT`, `CONFIDENTIAL`).
                    - `SYSTEM_ADMIN`: Full governance, cross-department administration, and FinOps audit analytics (`/api/v1/admin/**`).

                    ### Quick Try-it-out (`dev` profile)
                    1. Execute `POST /api/v1/auth/login` with pre-filled dev credentials (`manager.hr@documind.ai` / `DocuMind@2026!`, or `admin@documind.ai`, `employee.sales@documind.ai`).
                    2. Copy `accessToken` from the response, click **Authorize**, paste it into `bearerAuth`, and test any protected endpoint directly.
                    3. Note: Swagger UI and `/v3/api-docs` are disabled by default when `SPRING_PROFILES_ACTIVE=prod`.""")
                .contact(new Contact().name("DocuMind AI Engineering")));
    }

    @Bean
    public OpenApiCustomizer docuMindOpenApiCustomizer() {
        return openApi -> {
            Components components = ensureComponents(openApi);
            registerProblemDetailSchema(components);
            registerSseEventSchemas(components);

            if (openApi.getPaths() != null) {
                openApi.getPaths().forEach((path, pathItem) -> customizePathOperations(path, pathItem));
            }
            // SpringDoc registers SseEmitter from ResponseEntity<SseEmitter> before customizers replace it with text/event-stream
            components.getSchemas().remove("SseEmitter");
        };
    }

    private static Components ensureComponents(OpenAPI openApi) {
        Components components = openApi.getComponents();
        if (components == null) {
            components = new Components();
            openApi.setComponents(components);
        }
        if (components.getSchemas() == null) {
            components.setSchemas(new LinkedHashMap<>());
        }
        return components;
    }

    private static void registerProblemDetailSchema(Components components) {
        if (components.getSchemas().containsKey(PROBLEM_DETAIL_SCHEMA)) {
            return;
        }
        Schema<?> schema = new ObjectSchema()
            .description("RFC 7807 / RFC 9110 Problem Details error payload returned for all 4xx/5xx API failures.")
            .addProperty("type", new StringSchema().format("uri").example("about:blank"))
            .addProperty("title", new StringSchema().example("Document Access Denied"))
            .addProperty("status", new IntegerSchema().format("int32").example(403))
            .addProperty("detail", new StringSchema().example("You do not have permission to access this document"))
            .addProperty("instance", new StringSchema().format("uri").example("/api/v1/documents/11111111-1111-1111-1111-111111111111"))
            .addProperty("errorCode", new StringSchema().example("DOCUMENT_ACCESS_DENIED"))
            .addProperty("retryAfterSeconds", new IntegerSchema().format("int64").nullable(true).example(45));
        components.addSchemas(PROBLEM_DETAIL_SCHEMA, schema);
    }

    private static void registerSseEventSchemas(Components components) {
        ModelConverters converters = ModelConverters.getInstance();
        for (Class<?> eventClass : List.of(
            ChatStreamCitationsEvent.class,
            ChatStreamTokenEvent.class,
            ChatStreamDoneEvent.class,
            ChatStreamErrorEvent.class
        )) {
            ResolvedSchema resolved = converters.readAllAsResolvedSchema(eventClass);
            if (resolved == null) {
                continue;
            }
            if (resolved.referencedSchemas != null) {
                resolved.referencedSchemas.forEach((name, schema) -> components.getSchemas().putIfAbsent(name, schema));
            }
            if (resolved.schema != null && resolved.schema.getName() != null) {
                components.getSchemas().putIfAbsent(resolved.schema.getName(), resolved.schema);
            }
        }
    }

    private static void customizePathOperations(String path, PathItem pathItem) {
        pathItem.readOperationsMap().forEach((httpMethod, operation) -> {
            if (operation.getResponses() == null) {
                operation.setResponses(new ApiResponses());
            }
            if ("/api/v1/chat/stream".equals(path) && httpMethod == PathItem.HttpMethod.POST) {
                enrichSseStreamResponse(operation);
            }
            if ("/api/v1/documents/{id}/content".equals(path) && httpMethod == PathItem.HttpMethod.GET) {
                enrichDocumentContentEndpoint(operation);
            }
            attachStandardErrorResponses(path, httpMethod, operation.getResponses());
        });
    }

    private static void enrichSseStreamResponse(Operation operation) {
        ApiResponses responses = operation.getResponses();
        MediaType sseMedia = new MediaType()
            .schema(new StringSchema().description(
                "Server-Sent Events wire stream emitting ChatStreamCitationsEvent, ChatStreamTokenEvent, "
                    + "ChatStreamDoneEvent, and ChatStreamErrorEvent JSON payloads."
            ))
            .example(SSE_STREAM_EXAMPLE);
        Content content = new Content().addMediaType(MEDIA_EVENT_STREAM, sseMedia);
        ApiResponse okResponse = responses.get("200");
        if (okResponse == null) {
            okResponse = new ApiResponse().description("Typed SSE stream established");
            responses.addApiResponse("200", okResponse);
        }
        okResponse.setContent(content);
    }

    private static void enrichDocumentContentEndpoint(Operation operation) {
        operation.setSecurity(List.of());
        ApiResponses responses = operation.getResponses();
        responses.addApiResponse("200", new ApiResponse()
            .description("Full inline document stream from MinIO")
            .content(newBinaryContent()));
        responses.addApiResponse("206", new ApiResponse()
            .description("Partial byte-range inline document stream (HTTP Range header)")
            .content(newBinaryContent()));
    }

    private static Content newBinaryContent() {
        return new Content().addMediaType(MEDIA_OCTET_STREAM, new MediaType().schema(new BinarySchema()));
    }

    private static void attachStandardErrorResponses(String path, PathItem.HttpMethod method, ApiResponses responses) {
        addProblemIfAbsent(
            responses,
            "400",
            "Validation or malformed request error (VALIDATION_ERROR, MALFORMED_JSON_REQUEST, or domain INVALID_*_REQUEST)",
            "VALIDATION_ERROR",
            400,
            "Request validation failed",
            path
        );

        if ("/api/v1/auth/login".equals(path)) {
            addProblemIfAbsent(responses, "401", "Invalid email or password",
                "INVALID_CREDENTIALS", 401, "Invalid email or password", path);
            addProblemIfAbsent(responses, "403", "User account is disabled",
                "ACCOUNT_DISABLED", 403, "User account is disabled", path);
            addProblemIfAbsent(responses, "429", "Login rate limit exceeded",
                "RATE_LIMIT_EXCEEDED", 429, "Too many login attempts; retry later", path);
            addProblemIfAbsent(responses, "503", "Rate limiting store (Redis) is temporarily unavailable",
                "RATE_LIMIT_STORE_UNAVAILABLE", 503, "Rate limiting store is temporarily unavailable", path);
            return;
        }

        if ("/api/v1/auth/refresh".equals(path)) {
            addProblemIfAbsent(
                responses,
                "401",
                "Invalid, expired, revoked, or reused refresh token (INVALID_TOKEN, TOKEN_EXPIRED, TOKEN_REVOKED, REFRESH_TOKEN_REUSED)",
                "INVALID_TOKEN",
                401,
                "Refresh token is invalid",
                path
            );
            addProblemIfAbsent(responses, "429", "Refresh rate limit exceeded",
                "RATE_LIMIT_EXCEEDED", 429, "Too many token refresh attempts; retry later", path);
            addProblemIfAbsent(
                responses,
                "503",
                "Redis authentication revocation or rate-limit store temporarily unavailable (AUTH_STATE_STORE_UNAVAILABLE, RATE_LIMIT_STORE_UNAVAILABLE)",
                "AUTH_STATE_STORE_UNAVAILABLE",
                503,
                "Authentication revocation store is temporarily unavailable",
                path
            );
            return;
        }

        if ("/api/v1/documents/{id}/content".equals(path)) {
            addProblemIfAbsent(
                responses,
                "403",
                "Missing, invalid, expired, revoked preview token or insufficient document ACL",
                "DOCUMENT_ACCESS_DENIED",
                403,
                "You do not have permission to access this document",
                path
            );
            addProblemIfAbsent(
                responses,
                "404",
                "Document, version, or requested storage object not found",
                "RESOURCE_NOT_FOUND",
                404,
                "Document not found",
                path
            );
            responses.putIfAbsent("416", new ApiResponse()
                .description("Requested byte range is outside the document bounds")
                .addHeaderObject("Content-Range", new Header()
                    .description("Unsatisfiable range total document size (e.g., bytes */1024)")
                    .schema(new StringSchema().example("bytes */1024"))));
            addProblemIfAbsent(
                responses,
                "502",
                "Document storage service (MinIO) temporarily unavailable",
                "STORAGE_UNAVAILABLE",
                502,
                "Document storage service is temporarily unavailable",
                path
            );
            addProblemIfAbsent(
                responses,
                "503",
                "Authentication revocation store (Redis) is temporarily unavailable",
                "AUTH_STATE_STORE_UNAVAILABLE",
                503,
                "Authentication revocation store is temporarily unavailable",
                path
            );
            return;
        }

        addProblemIfAbsent(responses, "401", "Missing, expired, or revoked authentication credentials",
            "AUTHENTICATION_REQUIRED", 401, "Authenticated security principal is required", path);
        addProblemIfAbsent(
            responses,
            "503",
            "Redis authentication revocation or rate-limit store temporarily unavailable (AUTH_STATE_STORE_UNAVAILABLE, RATE_LIMIT_STORE_UNAVAILABLE)",
            "AUTH_STATE_STORE_UNAVAILABLE",
            503,
            "Authentication revocation store is temporarily unavailable",
            path
        );

        if ("/api/v1/auth/logout".equals(path)) {
            addProblemIfAbsent(responses, "403", "Supplied refresh token does not belong to the authenticated user",
                "ACCESS_DENIED", 403, "Insufficient permissions to access this resource", path);
        } else if (path.startsWith("/api/v1/chat")) {
            addProblemIfAbsent(responses, "403", "Caller lacks access to requested department scope",
                "DOCUMENT_ACCESS_DENIED", 403, "Department access denied for the requested scope", path);
            addProblemIfAbsent(responses, "404", "Chat session not found or not owned by caller",
                "RESOURCE_NOT_FOUND", 404, "Chat session not found", path);
            if ("/api/v1/chat/ask".equals(path) || "/api/v1/chat/stream".equals(path)) {
                addProblemIfAbsent(responses, "429", "Role-based chat rate limit exceeded (15/30/60 rpm)",
                    "RATE_LIMIT_EXCEEDED", 429, "Chat rate limit exceeded for caller role", path);
                addProblemIfAbsent(responses, "502", "Upstream LLM provider temporarily unavailable",
                    "LLM_PROVIDER_UNAVAILABLE", 502, "Language model service is temporarily unavailable", path);
            }
        } else if (path.startsWith("/api/v1/documents")) {
            addProblemIfAbsent(responses, "403", "Insufficient role or department permission for document",
                "DOCUMENT_ACCESS_DENIED", 403, "You do not have permission to access or modify this document", path);
            addProblemIfAbsent(responses, "404", "Document or requested storage object not found",
                "RESOURCE_NOT_FOUND", 404, "Document not found", path);
            addProblemIfAbsent(responses, "502", "Document storage service (MinIO) temporarily unavailable",
                "STORAGE_UNAVAILABLE", 502, "Document storage service is temporarily unavailable", path);
            if ("/api/v1/documents/upload".equals(path)
                || ("/api/v1/documents/{id}".equals(path) && method == PathItem.HttpMethod.PUT)) {
                addProblemIfAbsent(responses, "409", "Duplicate document content (SHA-256) in department",
                    "DUPLICATE_DOCUMENT", 409, "An active document with identical SHA-256 content already exists", path);
                addProblemIfAbsent(responses, "413", "Uploaded file exceeds 50MB limit",
                    "DOCUMENT_TOO_LARGE", 413, "Uploaded document exceeds maximum allowed size of 50MB", path);
                addProblemIfAbsent(responses, "415", "Unsupported file extension or signature",
                    "UNSUPPORTED_DOCUMENT_TYPE", 415, "Only .pdf, .docx, .txt, and .md files are supported", path);
                addProblemIfAbsent(responses, "429", "Role-based upload rate limit exceeded (5/10 rpm)",
                    "RATE_LIMIT_EXCEEDED", 429, "Document upload rate limit exceeded", path);
            } else if ("/api/v1/documents/{id}".equals(path) && method == PathItem.HttpMethod.PATCH) {
                addProblemIfAbsent(responses, "409", "Duplicate document content (SHA-256) in target department during ownership transfer",
                    "DUPLICATE_DOCUMENT", 409, "A document with identical content already exists in the target department", path);
            }
        } else if (path.startsWith("/api/v1/admin")) {
            addProblemIfAbsent(responses, "403", "Requires SYSTEM_ADMIN role",
                "ACCESS_DENIED", 403, "Access denied: SYSTEM_ADMIN role required", path);
            if (path.contains("{id}") || ("/api/v1/admin/users".equals(path) && method == PathItem.HttpMethod.POST)) {
                addProblemIfAbsent(responses, "404", "Administrative target resource not found",
                    "RESOURCE_NOT_FOUND", 404, "Requested administrative resource was not found", path);
            }
            if (method == PathItem.HttpMethod.POST || method == PathItem.HttpMethod.PATCH || method == PathItem.HttpMethod.DELETE) {
                String conflictCode = path.startsWith("/api/v1/admin/departments")
                    ? "DUPLICATE_DEPARTMENT_CODE"
                    : "DUPLICATE_EMAIL";
                addProblemIfAbsent(
                    responses,
                    "409",
                    "Administrative conflict (DUPLICATE_DEPARTMENT_CODE, DEPARTMENT_IN_USE, DUPLICATE_EMAIL, ADMIN_SELF_MODIFICATION_FORBIDDEN, LAST_ACTIVE_ADMIN)",
                    conflictCode,
                    409,
                    "Resource conflicts with existing records or active references",
                    path
                );
            }
        }
    }

    private static void addProblemIfAbsent(
        ApiResponses responses,
        String code,
        String description,
        String errorCode,
        int status,
        String detail,
        String instance
    ) {
        if (responses.containsKey(code)) {
            return;
        }
        Map<String, Object> example = new LinkedHashMap<>();
        example.put("type", "about:blank");
        example.put("title", description);
        example.put("status", status);
        example.put("detail", detail);
        example.put("instance", instance);
        example.put("errorCode", errorCode);
        if (status == 429) {
            example.put("retryAfterSeconds", 45);
        }

        MediaType mediaType = new MediaType()
            .schema(new Schema<>().$ref("#/components/schemas/" + PROBLEM_DETAIL_SCHEMA))
            .example(example);
        responses.addApiResponse(code, new ApiResponse()
            .description(description)
            .content(new Content().addMediaType(MEDIA_PROBLEM_JSON, mediaType)));
    }
}
