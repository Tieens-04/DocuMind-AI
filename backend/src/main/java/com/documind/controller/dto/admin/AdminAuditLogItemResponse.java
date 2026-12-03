package com.documind.controller.dto.admin;

import com.documind.domain.entity.AuditLogEntity;
import com.documind.domain.entity.DepartmentEntity;
import com.documind.domain.entity.UserEntity;
import com.documind.domain.enums.AuditActionType;
import com.documind.domain.enums.CacheTier;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * Administrative read projection of an {@link AuditLogEntity} across all governance action types.
 */
@Schema(description = "Audit log item recording chat, upload, rate-limit, and security events")
public record AdminAuditLogItemResponse(
    @Schema(description = "Audit log record UUID", example = "44444444-4444-4444-4444-444444444444")
    UUID id,
    @Schema(description = "Actor user UUID", nullable = true)
    UUID userId,
    @Schema(description = "Actor email address", example = "manager.hr@documind.ai", nullable = true)
    String userEmail,
    @Schema(description = "Attributed department UUID", nullable = true)
    UUID departmentId,
    @Schema(description = "Attributed department code", example = "HR", nullable = true)
    String departmentCode,
    @Schema(description = "Attributed department name", example = "Hành chính Nhân sự", nullable = true)
    String departmentName,
    @Schema(description = "Associated chat session UUID when applicable", nullable = true)
    UUID sessionId,
    @Schema(description = "Audited action type", example = "CHAT_QUERY")
    AuditActionType actionType,
    @Schema(description = "Submitted query or action detail", nullable = true)
    String queryText,
    @Schema(description = "Whether the RAG pipeline abstained with safe refusal", example = "false")
    boolean abstained,
    @Schema(description = "Whether the request hit L1 or L2 cache", example = "true")
    boolean cacheHit,
    @Schema(description = "Cache tier (NONE, L1, L2)", example = "L1")
    CacheTier cacheTier,
    @Schema(description = "Prompt tokens consumed", example = "0")
    int promptTokens,
    @Schema(description = "Completion tokens generated", example = "0")
    int completionTokens,
    @Schema(description = "Combined token count", example = "0")
    long totalTokens,
    @Schema(description = "Request latency in milliseconds", example = "42")
    long latencyMs,
    @Schema(description = "LLM provider or cache subsystem", example = "cache", nullable = true)
    String provider,
    @Schema(description = "HTTP status code returned", example = "200")
    int statusCode,
    @Schema(description = "Resolved client IP address", example = "127.0.0.1", nullable = true)
    String ipAddress,
    @Schema(description = "Event creation timestamp (UTC)", example = "2026-12-03T12:05:00Z")
    OffsetDateTime createdAt
) {

    public static AdminAuditLogItemResponse fromEntity(AuditLogEntity entity) {
        Objects.requireNonNull(entity, "entity must not be null");
        UserEntity user = entity.getUser();
        DepartmentEntity department = entity.getDepartment();
        int prompt = entity.getPromptTokens() != null ? Math.max(0, entity.getPromptTokens()) : 0;
        int completion = entity.getCompletionTokens() != null ? Math.max(0, entity.getCompletionTokens()) : 0;
        long latency = entity.getLatencyMs() != null ? Math.max(0L, entity.getLatencyMs()) : 0L;
        int statusCode = entity.getStatusCode() != null ? entity.getStatusCode() : 200;
        CacheTier tier = entity.getCacheTier() != null ? entity.getCacheTier() : CacheTier.NONE;

        return new AdminAuditLogItemResponse(
            entity.getId(),
            entity.getUserId(),
            user != null ? user.getEmail() : null,
            entity.getDepartmentId(),
            department != null ? department.getCode() : null,
            department != null ? department.getName() : null,
            entity.getSessionId(),
            entity.getActionType(),
            entity.getQueryText(),
            entity.isAbstained(),
            entity.isCacheHit(),
            tier,
            prompt,
            completion,
            (long) prompt + completion,
            latency,
            entity.getProvider(),
            statusCode,
            entity.getIpAddress(),
            entity.getCreatedAt()
        );
    }
}
