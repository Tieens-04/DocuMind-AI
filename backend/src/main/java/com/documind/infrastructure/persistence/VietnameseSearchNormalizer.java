package com.documind.infrastructure.persistence;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Shared Vietnamese diacritic-folding utilities for Java search query normalization and
 * PostgreSQL 16 JPA Criteria predicates ({@code translate(lower(normalize(column)), ...)}).
 */
public final class VietnameseSearchNormalizer {

    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");

    static final String VI_ACCENTED_SOURCE =
        "àáạảãâầấậẩẫăằắặẳẵ"
            + "èéẹẻẽêềếệểễ"
            + "ìíịỉĩ"
            + "òóọỏõôồốộổỗơờớợởỡ"
            + "ùúụủũưừứựửữ"
            + "ỳýỵỷỹ"
            + "đ"
            + "ÀÁẠẢÃÂẦẤẬẨẪĂẰẮẶẲẴ"
            + "ÈÉẸẺẼÊỀẾỆỂỄ"
            + "ÌÍỊỈĨ"
            + "ÒÓỌỎÕÔỒỐỘỔỖƠỜỚỢỞỠ"
            + "ÙÚỤỦŨƯỪỨỰỬỮ"
            + "ỲÝỴỶỸ"
            + "Đ";

    static final String VI_ASCII_TARGET =
        "aaaaaaaaaaaaaaaaa"
            + "eeeeeeeeeee"
            + "iiiii"
            + "ooooooooooooooooo"
            + "uuuuuuuuuuu"
            + "yyyyy"
            + "d"
            + "aaaaaaaaaaaaaaaaa"
            + "eeeeeeeeeee"
            + "iiiii"
            + "ooooooooooooooooo"
            + "uuuuuuuuuuu"
            + "yyyyy"
            + "d";

    static {
        if (VI_ACCENTED_SOURCE.length() != VI_ASCII_TARGET.length()) {
            throw new IllegalStateException("Vietnamese accent translation tables must have identical lengths");
        }
    }

    private VietnameseSearchNormalizer() {
    }

    public static String normalizeForSearch(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String nfd = Normalizer.normalize(raw.trim(), Normalizer.Form.NFD);
        String stripped = COMBINING_MARKS.matcher(nfd).replaceAll("")
            .replace('đ', 'd')
            .replace('Đ', 'd')
            .toLowerCase(Locale.ROOT)
            .trim();
        return stripped.isEmpty() ? null : stripped;
    }

    public static String escapeLikeLiteral(String value) {
        if (value == null) {
            return "";
        }
        return value
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_");
    }

    public static Expression<String> accentFoldedExpression(CriteriaBuilder cb, Expression<String> column) {
        Expression<String> nfcColumn = cb.function("normalize", String.class, column);
        Expression<String> lowered = cb.lower(nfcColumn);
        return cb.function(
            "translate",
            String.class,
            lowered,
            cb.literal(VI_ACCENTED_SOURCE),
            cb.literal(VI_ASCII_TARGET)
        );
    }
}
