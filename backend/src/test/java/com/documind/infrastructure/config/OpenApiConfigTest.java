package com.documind.infrastructure.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.junit.jupiter.api.Test;
import org.springdoc.core.customizers.OpenApiCustomizer;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OpenApiConfigTest {

    private final OpenApiConfig openApiConfig = new OpenApiConfig();

    @Test
    void docuMindOpenApiConfiguresBearerJwtAndDevTryItOutGuide() {
        OpenAPI openApi = openApiConfig.docuMindOpenApi();

        assertThat(openApi.getInfo().getTitle()).isEqualTo("DocuMind AI API");
        assertThat(openApi.getInfo().getVersion()).isEqualTo("v1.0.0");
        assertThat(openApi.getInfo().getDescription()).contains("manager.hr@documind.ai");
        assertThat(openApi.getInfo().getDescription()).contains("Authorize");

        SecurityScheme scheme = openApi.getComponents().getSecuritySchemes().get(OpenApiConfig.BEARER_AUTH_SCHEME);
        assertThat(scheme).isNotNull();
        assertThat(scheme.getType()).isEqualTo(SecurityScheme.Type.HTTP);
        assertThat(scheme.getScheme()).isEqualTo("bearer");
        assertThat(scheme.getBearerFormat()).isEqualTo("JWT");

        assertThat(openApi.getSecurity())
            .anySatisfy(req -> assertThat(req).containsKey(OpenApiConfig.BEARER_AUTH_SCHEME));
    }

    @Test
    void customizerRegistersProblemDetailSseSchemasErrorContractsAndContentAuth() {
        OpenAPI openApi = openApiConfig.docuMindOpenApi();
        Paths paths = new Paths()
            .addPathItem("/api/v1/auth/login", new PathItem().post(new Operation()
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")))))
            .addPathItem("/api/v1/auth/refresh", new PathItem().post(new Operation()
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")))))
            .addPathItem("/api/v1/chat/stream", new PathItem().post(new Operation()
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("SSE stream")))))
            .addPathItem("/api/v1/documents/upload", new PathItem().post(new Operation()
                .responses(new ApiResponses().addApiResponse("202", new ApiResponse().description("Accepted")))))
            .addPathItem("/api/v1/documents/{id}", new PathItem().patch(new Operation()
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")))))
            .addPathItem("/api/v1/documents/{id}/content", new PathItem().get(new Operation()
                .responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK")))))
            .addPathItem("/api/v1/admin/users", new PathItem()
                .get(new Operation().responses(new ApiResponses().addApiResponse("200", new ApiResponse().description("OK"))))
                .post(new Operation().responses(new ApiResponses().addApiResponse("201", new ApiResponse().description("Created")))))
            .addPathItem("/api/v1/admin/departments", new PathItem().post(new Operation()
                .responses(new ApiResponses().addApiResponse("201", new ApiResponse().description("Created")))));
        openApi.setPaths(paths);

        OpenApiCustomizer customizer = openApiConfig.docuMindOpenApiCustomizer();
        customizer.customise(openApi);

        Components components = openApi.getComponents();
        assertThat(components.getSchemas()).containsKeys(
            OpenApiConfig.PROBLEM_DETAIL_SCHEMA,
            "ChatStreamCitationsEvent",
            "ChatStreamTokenEvent",
            "ChatStreamDoneEvent",
            "ChatStreamErrorEvent"
        );

        Schema<?> problemDetailSchema = components.getSchemas().get(OpenApiConfig.PROBLEM_DETAIL_SCHEMA);
        assertThat(problemDetailSchema.getProperties()).containsKeys(
            "type", "title", "status", "detail", "instance", "errorCode", "retryAfterSeconds"
        );

        Operation streamOp = openApi.getPaths().get("/api/v1/chat/stream").getPost();
        MediaType sseMedia = streamOp.getResponses().get("200").getContent().get("text/event-stream");
        assertThat(sseMedia).isNotNull();
        String sseExample = String.valueOf(sseMedia.getExample());
        assertThat(sseExample)
            .contains("event: citations", "event: token", "event: done", "event: error", "\"presignedUrl\"", "\"docVersion\"")
            .doesNotContain("\"previewUrl\"", "\"departmentCode\"", "\"accessLevel\"");
        assertThat(streamOp.getResponses()).containsKeys("400", "401", "403", "404", "429", "502", "503");
        assertProblemErrorCode(streamOp, "400", "VALIDATION_ERROR");
        assertProblemErrorCode(streamOp, "429", "RATE_LIMIT_EXCEEDED");
        assertProblemErrorCode(streamOp, "502", "LLM_PROVIDER_UNAVAILABLE");
        assertProblemErrorCode(streamOp, "503", "AUTH_STATE_STORE_UNAVAILABLE");

        Operation uploadOp = openApi.getPaths().get("/api/v1/documents/upload").getPost();
        assertThat(uploadOp.getResponses()).containsKeys("400", "401", "403", "404", "409", "413", "415", "429", "502", "503");
        assertProblemErrorCode(uploadOp, "404", "RESOURCE_NOT_FOUND");
        assertProblemErrorCode(uploadOp, "409", "DUPLICATE_DOCUMENT");
        assertProblemErrorCode(uploadOp, "502", "STORAGE_UNAVAILABLE");

        Operation patchDocumentOp = openApi.getPaths().get("/api/v1/documents/{id}").getPatch();
        assertProblemErrorCode(patchDocumentOp, "409", "DUPLICATE_DOCUMENT");

        Operation contentOp = openApi.getPaths().get("/api/v1/documents/{id}/content").getGet();
        assertThat(contentOp.getSecurity()).isEmpty();
        assertThat(contentOp.getResponses()).containsKeys("200", "206", "400", "403", "404", "416", "502", "503");
        assertThat(contentOp.getResponses()).doesNotContainKey("401");
        assertProblemErrorCode(contentOp, "403", "DOCUMENT_ACCESS_DENIED");
        assertProblemErrorCode(contentOp, "404", "RESOURCE_NOT_FOUND");
        assertProblemErrorCode(contentOp, "502", "STORAGE_UNAVAILABLE");
        assertProblemErrorCode(contentOp, "503", "AUTH_STATE_STORE_UNAVAILABLE");
        ApiResponse range416 = contentOp.getResponses().get("416");
        assertThat(range416.getContent()).isNull();
        assertThat(range416.getHeaders()).containsKey("Content-Range");
        assertThat(range416.getHeaders().get("Content-Range").getSchema().getExample()).isEqualTo("bytes */1024");
        var content200 = contentOp.getResponses().get("200").getContent();
        var content206 = contentOp.getResponses().get("206").getContent();
        assertThat(content200).isNotNull().containsKey("application/octet-stream");
        assertThat(content206).isNotNull().containsKey("application/octet-stream");
        assertThat(content200).isNotSameAs(content206);
        assertThat(content200.get("application/octet-stream").getSchema().getFormat()).isEqualTo("binary");
        assertThat(content206.get("application/octet-stream").getSchema().getFormat()).isEqualTo("binary");

        Operation adminUsersGetOp = openApi.getPaths().get("/api/v1/admin/users").getGet();
        assertThat(adminUsersGetOp.getResponses()).containsKeys("400", "401", "403", "503");
        assertThat(adminUsersGetOp.getResponses()).doesNotContainKey("404");
        assertThat(adminUsersGetOp.getResponses().get("403").getContent().get("application/problem+json").getSchema().get$ref())
            .isEqualTo("#/components/schemas/ProblemDetail");
        assertProblemErrorCode(openApi.getPaths().get("/api/v1/admin/users").getPost(), "404", "RESOURCE_NOT_FOUND");
        assertProblemErrorCode(openApi.getPaths().get("/api/v1/admin/users").getPost(), "409", "DUPLICATE_EMAIL");
        assertProblemErrorCode(openApi.getPaths().get("/api/v1/admin/departments").getPost(), "409", "DUPLICATE_DEPARTMENT_CODE");

        Operation loginOp = openApi.getPaths().get("/api/v1/auth/login").getPost();
        assertThat(loginOp.getResponses()).containsKeys("400", "401", "403", "429", "503");
        assertProblemErrorCode(loginOp, "400", "VALIDATION_ERROR");
        assertProblemErrorCode(loginOp, "401", "INVALID_CREDENTIALS");
        assertProblemErrorCode(loginOp, "403", "ACCOUNT_DISABLED");
        assertProblemErrorCode(loginOp, "429", "RATE_LIMIT_EXCEEDED");
        assertProblemErrorCode(loginOp, "503", "RATE_LIMIT_STORE_UNAVAILABLE");

        Operation refreshOp = openApi.getPaths().get("/api/v1/auth/refresh").getPost();
        assertThat(refreshOp.getResponses()).containsKeys("400", "401", "429", "503");
        assertThat(refreshOp.getResponses()).doesNotContainKey("403");
        assertProblemErrorCode(refreshOp, "401", "INVALID_TOKEN");
        assertProblemErrorCode(refreshOp, "429", "RATE_LIMIT_EXCEEDED");
        assertProblemErrorCode(refreshOp, "503", "AUTH_STATE_STORE_UNAVAILABLE");
        assertThat(refreshOp.getResponses().get("503").getDescription()).contains("RATE_LIMIT_STORE_UNAVAILABLE");
    }

    private static void assertProblemErrorCode(Operation operation, String statusCode, String expectedErrorCode) {
        MediaType mediaType = operation.getResponses().get(statusCode).getContent().get("application/problem+json");
        assertThat(mediaType).isNotNull();
        assertThat(mediaType.getExample()).isInstanceOf(Map.class);
        Map<?, ?> example = (Map<?, ?>) mediaType.getExample();
        assertThat(example.get("errorCode")).isEqualTo(expectedErrorCode);
    }
}
