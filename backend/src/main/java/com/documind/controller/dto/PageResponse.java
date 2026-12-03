package com.documind.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.data.domain.Page;

import java.util.List;
import java.util.Objects;

/**
 * Standardized paginated API response wrapper.
 */
public record PageResponse<T>(
    @Schema(description = "Items in the current page")
    List<T> items,
    @Schema(description = "Zero-based current page index", example = "0")
    int page,
    @Schema(description = "Requested page size", example = "20")
    int size,
    @Schema(description = "Total matching elements across all pages", example = "42")
    long totalElements,
    @Schema(description = "Total number of pages", example = "3")
    int totalPages
) {

    public PageResponse {
        items = items != null ? List.copyOf(items) : List.of();
    }

    public static <T> PageResponse<T> from(Page<T> page) {
        Objects.requireNonNull(page, "page must not be null");
        return new PageResponse<>(
            page.getContent(),
            page.getNumber(),
            page.getSize(),
            page.getTotalElements(),
            page.getTotalPages()
        );
    }
}
