package com.documind.infrastructure.persistence;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Path;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VietnameseSearchNormalizerTest {

    @Test
    void normalizeForSearchHandlesNullBlankCombiningOnlyAndVietnameseDiacritics() {
        assertThat(VietnameseSearchNormalizer.normalizeForSearch(null)).isNull();
        assertThat(VietnameseSearchNormalizer.normalizeForSearch("")).isNull();
        assertThat(VietnameseSearchNormalizer.normalizeForSearch("   \t\n ")).isNull();
        assertThat(VietnameseSearchNormalizer.normalizeForSearch("\u0301\u0300")).isNull();

        assertThat(VietnameseSearchNormalizer.normalizeForSearch("  Quyết Định Điều Chỉnh ĐẶC BIỆT  "))
            .isEqualTo("quyet dinh dieu chinh dac biet");
        assertThat(VietnameseSearchNormalizer.normalizeForSearch("Đơn giá 2026_v1%"))
            .isEqualTo("don gia 2026_v1%");
    }

    @Test
    void escapeLikeLiteralHandlesNullAndSqlWildcards() {
        assertThat(VietnameseSearchNormalizer.escapeLikeLiteral(null)).isEmpty();
        assertThat(VietnameseSearchNormalizer.escapeLikeLiteral("100%_test\\path"))
            .isEqualTo("100\\%\\_test\\\\path");
    }

    @Test
    @SuppressWarnings("unchecked")
    void accentFoldedExpressionBuildsNormalizeLowerAndTranslateCriteriaFunctions() {
        CriteriaBuilder cb = mock(CriteriaBuilder.class);
        Path<String> column = mock(Path.class);
        Expression<String> normalized = mock(Expression.class);
        Expression<String> lowered = mock(Expression.class);
        Expression<String> translated = mock(Expression.class);
        Expression<String> srcLiteral = mock(Expression.class);
        Expression<String> dstLiteral = mock(Expression.class);

        when(cb.function("normalize", String.class, column)).thenReturn(normalized);
        when(cb.lower(normalized)).thenReturn(lowered);
        when(cb.literal(VietnameseSearchNormalizer.VI_ACCENTED_SOURCE)).thenReturn(srcLiteral);
        when(cb.literal(VietnameseSearchNormalizer.VI_ASCII_TARGET)).thenReturn(dstLiteral);
        when(cb.function("translate", String.class, lowered, srcLiteral, dstLiteral)).thenReturn(translated);

        Expression<String> result = VietnameseSearchNormalizer.accentFoldedExpression(cb, column);

        assertThat(result).isSameAs(translated);
        verify(cb).function(eq("translate"), eq(String.class), eq(lowered), any(), any());
    }
}
