package com.documind.controller.dto;

import com.documind.domain.model.CitationPayload;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Structured citation returned in RAG responses, including source document version and inline preview link.
 */
@Schema(description = "Source citation grounded in a specific document chunk and authorized inline preview URL")
public record CitationDto(
    @Schema(description = "Source document UUID", example = "11111111-1111-1111-1111-111111111111")
    @JsonProperty("documentId") UUID documentId,
    @Schema(description = "Document version that produced the cited chunk", example = "1")
    @JsonProperty("docVersion") Integer docVersion,
    @Schema(description = "Original uploaded file name", example = "vn-hr-handbook-2026.pdf")
    @JsonProperty("fileName") String fileName,
    @Schema(description = "1-based PDF page number (null for non-paginated formats)", example = "4", nullable = true)
    @JsonProperty("pageNumber") Integer pageNumber,
    @Schema(description = "Nearest Markdown/DOCX section heading when available", example = "Annual Leave Policy", nullable = true)
    @JsonProperty("sectionHeading") String sectionHeading,
    @Schema(description = "Vector cosine similarity or normalized lexical RRF score", example = "0.892")
    @JsonProperty("similarityScore") double similarityScore,
    @Schema(description = "Relevant excerpt from the matched chunk (truncated to 500 chars)", example = "Full-time employees receive 15 days of paid annual leave per calendar year.")
    @JsonProperty("excerpt") String excerpt,
    @Schema(description = "Signed inline preview URL (or null if redacted/unavailable)", example = "/api/v1/documents/11111111-1111-1111-1111-111111111111/content?token=<signed-preview-token>#page=4", nullable = true)
    @JsonProperty("presignedUrl") String presignedUrl
) {

    @JsonCreator
    public CitationDto(
        @JsonProperty("documentId") UUID documentId,
        @JsonProperty("docVersion") Integer docVersion,
        @JsonProperty("fileName") String fileName,
        @JsonProperty("pageNumber") Integer pageNumber,
        @JsonProperty("sectionHeading") String sectionHeading,
        @JsonProperty("similarityScore") double similarityScore,
        @JsonProperty("excerpt") String excerpt,
        @JsonProperty("presignedUrl") String presignedUrl
    ) {
        this.documentId = documentId;
        this.docVersion = docVersion;
        this.fileName = fileName;
        this.pageNumber = pageNumber;
        this.sectionHeading = sectionHeading;
        this.similarityScore = similarityScore;
        this.excerpt = excerpt;
        this.presignedUrl = presignedUrl;
    }

    public CitationDto(
        UUID documentId,
        String fileName,
        Integer pageNumber,
        String sectionHeading,
        double similarityScore,
        String excerpt,
        String presignedUrl
    ) {
        this(documentId, null, fileName, pageNumber, sectionHeading, similarityScore, excerpt, presignedUrl);
    }

    /**
     * Maps this API citation to the persistent JSONB payload stored in {@code chat_messages.citations}
     * and {@code semantic_cache.citations}.
     *
     * @since DA-15
     */
    public CitationPayload toCitationPayload() {
        return new CitationPayload(documentId, docVersion, fileName, pageNumber, sectionHeading, similarityScore, excerpt);
    }
}
