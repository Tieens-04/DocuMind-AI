package com.documind.controller;

import com.documind.controller.dto.chat.ChatStreamCitationsEvent;
import com.documind.support.AbstractIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class OpenApiContractIntegrationTest extends AbstractIntegrationTest {

    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "patch", "delete");

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void devOpenApiDocsExposeAllOperationsSchemasSecurityAndZeroPrincipalLeaks() throws Exception {
        ResponseEntity<String> docsResponse = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(docsResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode root = objectMapper.readTree(docsResponse.getBody());

        JsonNode bearerAuth = root.at("/components/securitySchemes/bearerAuth");
        assertThat(bearerAuth.path("type").asText()).isEqualTo("http");
        assertThat(bearerAuth.path("scheme").asText()).isEqualTo("bearer");
        assertThat(bearerAuth.path("bearerFormat").asText()).isEqualTo("JWT");

        JsonNode schemas = root.at("/components/schemas");
        assertThat(schemas.has("ProblemDetail")).isTrue();
        assertThat(schemas.has("ChatStreamCitationsEvent")).isTrue();
        assertThat(schemas.has("ChatStreamTokenEvent")).isTrue();
        assertThat(schemas.has("ChatStreamDoneEvent")).isTrue();
        assertThat(schemas.has("ChatStreamErrorEvent")).isTrue();
        assertThat(schemas.has("CustomUserDetails")).isFalse();
        assertThat(schemas.has("SseEmitter")).isFalse();

        JsonNode paths = root.path("paths");
        assertThat(paths.size()).isGreaterThanOrEqualTo(24);

        int operationCount = 0;
        Iterator<Map.Entry<String, JsonNode>> pathFields = paths.fields();
        while (pathFields.hasNext()) {
            Map.Entry<String, JsonNode> pathEntry = pathFields.next();
            String path = pathEntry.getKey();
            Iterator<Map.Entry<String, JsonNode>> methodFields = pathEntry.getValue().fields();
            while (methodFields.hasNext()) {
                Map.Entry<String, JsonNode> methodEntry = methodFields.next();
                if (!HTTP_METHODS.contains(methodEntry.getKey())) {
                    continue;
                }
                operationCount++;
                JsonNode operation = methodEntry.getValue();
                assertThat(operation.path("summary").asText()).as("summary for %s %s", methodEntry.getKey(), path).isNotBlank();
                assertThat(operation.path("description").asText()).as("description for %s %s", methodEntry.getKey(), path).isNotBlank();
                assertThat(operation.path("tags").size()).as("tags for %s %s", methodEntry.getKey(), path).isGreaterThan(0);

                for (JsonNode param : operation.path("parameters")) {
                    assertThat(param.path("name").asText()).isNotEqualTo("principal");
                    assertThat(param.toString()).doesNotContain("CustomUserDetails");
                }
            }
        }
        assertThat(operationCount).isGreaterThanOrEqualTo(35);

        JsonNode loginOp = paths.path("/api/v1/auth/login").path("post");
        assertThat(loginOp.path("security").isArray()).isTrue();
        assertThat(loginOp.path("security").size()).isZero();
        assertThat(loginOp.at("/responses/403/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("ACCOUNT_DISABLED");
        assertThat(loginOp.path("responses").has("429")).isTrue();

        JsonNode refreshOp = paths.path("/api/v1/auth/refresh").path("post");
        assertThat(refreshOp.path("security").isArray()).isTrue();
        assertThat(refreshOp.path("security").size()).isZero();
        assertThat(refreshOp.path("responses").has("403")).isFalse();
        assertThat(refreshOp.path("responses").has("429")).isTrue();
        assertThat(refreshOp.at("/responses/429/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("RATE_LIMIT_EXCEEDED");

        JsonNode streamOp = paths.path("/api/v1/chat/stream").path("post");
        String sseExampleText = streamOp.at("/responses/200/content/text~1event-stream/example").asText();
        assertThat(sseExampleText)
            .contains("event: citations", "event: token", "event: done", "event: error", "\"presignedUrl\"", "\"docVersion\"")
            .doesNotContain("\"previewUrl\"", "\"departmentCode\"", "\"accessLevel\"");
        String citationsJsonLine = sseExampleText.lines()
            .filter(line -> line.startsWith("data: ") && line.contains("\"citations\""))
            .findFirst()
            .orElseThrow()
            .substring("data: ".length());
        ChatStreamCitationsEvent parsedCitationsEvent = objectMapper.readValue(citationsJsonLine, ChatStreamCitationsEvent.class);
        assertThat(parsedCitationsEvent.citations()).hasSize(1);
        assertThat(parsedCitationsEvent.citations().get(0).docVersion()).isEqualTo(1);
        assertThat(parsedCitationsEvent.citations().get(0).presignedUrl()).contains("token=<signed-preview-token>");
        assertThat(streamOp.path("responses").has("429")).isTrue();
        assertThat(streamOp.at("/responses/502/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("LLM_PROVIDER_UNAVAILABLE");
        assertThat(streamOp.path("responses").has("503")).isTrue();

        JsonNode contentOp = paths.path("/api/v1/documents/{id}/content").path("get");
        assertThat(contentOp.path("responses").has("401")).isFalse();
        assertThat(contentOp.path("responses").has("416")).isTrue();
        assertThat(contentOp.path("responses").path("416").has("content")).isFalse();
        assertThat(contentOp.at("/responses/416/headers/Content-Range/schema/example").asText())
            .isEqualTo("bytes */1024");
        assertThat(contentOp.at("/responses/403/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("DOCUMENT_ACCESS_DENIED");
        assertThat(contentOp.at("/responses/200/content/application~1octet-stream/schema/format").asText())
            .isEqualTo("binary");
        assertThat(contentOp.at("/responses/206/content/application~1octet-stream/schema/format").asText())
            .isEqualTo("binary");
        assertThat(contentOp.at("/responses/404/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(contentOp.at("/responses/502/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("STORAGE_UNAVAILABLE");
        assertThat(contentOp.path("security").isArray()).isTrue();
        assertThat(contentOp.path("security").size()).isZero();
        List<String> contentParams = contentOp.path("parameters").findValuesAsText("name");
        assertThat(contentParams).contains("id", "token");
        boolean tokenRequired = false;
        for (JsonNode param : contentOp.path("parameters")) {
            if ("token".equals(param.path("name").asText())) {
                tokenRequired = param.path("required").asBoolean(false);
            }
        }
        assertThat(tokenRequired).isTrue();

        JsonNode patchDocOp = paths.path("/api/v1/documents/{id}").path("patch");
        assertThat(patchDocOp.at("/responses/409/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("DUPLICATE_DOCUMENT");

        JsonNode createAdminUserOp = paths.path("/api/v1/admin/users").path("post");
        assertThat(createAdminUserOp.at("/responses/404/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(createAdminUserOp.at("/responses/409/content/application~1problem+json/example/errorCode").asText())
            .isEqualTo("DUPLICATE_EMAIL");
        assertThat(paths.path("/api/v1/admin/users").path("get").at("/responses/404").isMissingNode()).isTrue();

        JsonNode loginSchema = schemas.path("LoginRequest").path("properties");
        assertThat(loginSchema.at("/email/example").asText()).isEqualTo("manager.hr@documind.ai");
        assertThat(loginSchema.at("/password/example").asText()).isEqualTo("DocuMind@2026!");

        JsonNode tokenSchema = schemas.path("AuthTokenResponse").path("properties");
        assertThat(tokenSchema.at("/accessToken/example").asText()).isEqualTo("<jwt-access-token>");
        assertThat(tokenSchema.at("/refreshToken/example").asText()).isEqualTo("<opaque-refresh-token>");

        ResponseEntity<String> swaggerUi = restTemplate.getForEntity("/swagger-ui/index.html", String.class);
        assertThat(swaggerUi.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
