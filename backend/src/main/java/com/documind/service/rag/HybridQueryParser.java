package com.documind.service.rag;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts exact alphanumeric document/clause identifiers for {@code phraseto_tsquery} matching
 * and filters grammatical VN/EN stopwords into normalized content terms for hybrid FTS retrieval.
 */
public final class HybridQueryParser {

    static final int MAX_EXACT_CODES = 8;
    static final int MAX_CONTENT_TERMS = 24;

    private static final Pattern STRUCTURED_CODE_PATTERN = Pattern.compile(
        "(?<![\\p{L}\\p{N}])(?=[\\p{L}\\p{N}/-]*\\p{L})(?=[\\p{L}\\p{N}/-]*\\d)\\p{L}[\\p{L}\\p{N}]{1,}(?:[-/][\\p{L}\\p{N}]+){2,}(?![\\p{L}\\p{N}])"
    );
    private static final Pattern STANDARD_CODE_PATTERN = Pattern.compile(
        "(?<![\\p{L}\\p{N}])(?:ISO(?:/IEC)?|NIST(?:\\s+SP)?|RFC|IEEE|IEC|TCVN|QCVN)\\s+\\d+(?:[-.:]\\d+)*(?![\\p{L}\\p{N}])",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern CLAUSE_CODE_PATTERN = Pattern.compile(
        "(?<![\\p{L}\\p{N}])(?:(?:Điều|Article|Clause|Mục|Section|Phụ\\s+lục)\\s+\\d+\\.\\d+(?:\\.\\d+)*|Khoản\\s+\\d+(?:\\.\\d+)*)(?![\\p{L}\\p{N}])",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
    );
    private static final Pattern NON_TOKEN_SPLIT = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern MULTI_WHITESPACE = Pattern.compile("\\s+");

    private static final Set<String> STOPWORDS = Set.of(
        "là", "gì", "của", "và", "các", "những", "trong", "cho", "với", "về", "từ", "khi", "nào",
        "như", "thế", "bao", "nhiêu", "được", "có", "không", "theo", "tại", "trên", "dưới", "đến",
        "để", "này", "đó", "kia", "một", "hai", "hay", "hoặc", "bị", "do", "nếu", "thì", "mà",
        "vì", "bởi", "sau", "trước", "đã", "đang", "sẽ", "cần", "phải", "nên", "thể", "cũng",
        "rất", "hơn", "nhất", "làm", "sao", "ai", "đâu", "tôi", "bạn", "chúng", "ta", "họ",
        "mình", "còn", "lại", "qua", "vào", "ra", "lên", "xuống", "hãy", "vui", "lòng", "biết",
        "nêu", "nói", "giúp", "xem", "hỏi",
        "the", "is", "are", "was", "were", "be", "been", "being", "am", "what", "which", "who",
        "whom", "whose", "where", "when", "why", "how", "of", "and", "or", "in", "on", "at",
        "to", "for", "with", "about", "from", "by", "as", "into", "through", "during", "before",
        "after", "above", "below", "between", "under", "over", "an", "if", "then", "than", "that",
        "this", "these", "those", "it", "its", "we", "you", "they", "he", "she", "does", "did",
        "can", "could", "will", "would", "shall", "should", "may", "might", "must", "have", "has",
        "had", "not", "no", "yes", "all", "any", "each", "many", "much", "some", "such", "only",
        "own", "same", "so", "too", "very", "just", "there", "here", "please", "tell", "me"
    );

    private HybridQueryParser() {
    }

    public static ParsedHybridQuery parse(String query) {
        if (query == null || query.isBlank()) {
            return new ParsedHybridQuery(List.of(), List.of());
        }
        String normalized = Normalizer.isNormalized(query, Normalizer.Form.NFC)
            ? query.trim()
            : Normalizer.normalize(query, Normalizer.Form.NFC).trim();

        Map<String, ExtractedCode> exactCodesByLower = new LinkedHashMap<>();
        collectMatches(STRUCTURED_CODE_PATTERN, CodeType.STRUCTURED, normalized, exactCodesByLower);
        collectMatches(STANDARD_CODE_PATTERN, CodeType.STANDARD, normalized, exactCodesByLower);
        collectMatches(CLAUSE_CODE_PATTERN, CodeType.CLAUSE, normalized, exactCodesByLower);

        Set<String> terms = new LinkedHashSet<>();
        for (String rawToken : NON_TOKEN_SPLIT.split(normalized.toLowerCase(Locale.ROOT))) {
            if (rawToken.length() < 2 || STOPWORDS.contains(rawToken)) {
                continue;
            }
            terms.add(rawToken);
            if (terms.size() >= MAX_CONTENT_TERMS) {
                break;
            }
        }

        return new ParsedHybridQuery(
            List.copyOf(new ArrayList<>(exactCodesByLower.values())),
            List.copyOf(new ArrayList<>(terms))
        );
    }

    private static void collectMatches(
        Pattern pattern,
        CodeType type,
        String text,
        Map<String, ExtractedCode> target
    ) {
        if (target.size() >= MAX_EXACT_CODES) {
            return;
        }
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            if (target.size() >= MAX_EXACT_CODES) {
                break;
            }
            String collapsed = MULTI_WHITESPACE.matcher(matcher.group().trim()).replaceAll(" ");
            if (!collapsed.isEmpty()) {
                target.putIfAbsent(collapsed.toLowerCase(Locale.ROOT), new ExtractedCode(collapsed, type));
            }
        }
    }

    public enum CodeType {
        STRUCTURED,
        STANDARD,
        CLAUSE
    }

    public record ExtractedCode(String value, CodeType type) {
    }

    public record ParsedHybridQuery(List<ExtractedCode> codes, List<String> contentTerms) {

        public ParsedHybridQuery {
            codes = codes != null ? List.copyOf(codes) : List.of();
            contentTerms = contentTerms != null ? List.copyOf(contentTerms) : List.of();
        }

        public List<String> structuredCodes() {
            return codes.stream()
                .filter(c -> c.type() == CodeType.STRUCTURED)
                .map(ExtractedCode::value)
                .toList();
        }

        public List<String> scopedCodes() {
            return codes.stream()
                .filter(c -> c.type() != CodeType.STRUCTURED)
                .map(ExtractedCode::value)
                .toList();
        }

        public List<String> exactCodes() {
            return codes.stream().map(ExtractedCode::value).toList();
        }

        public boolean hasStructuredCodes() {
            return codes.stream().anyMatch(c -> c.type() == CodeType.STRUCTURED);
        }

        public boolean hasScopedCodes() {
            return codes.stream().anyMatch(c -> c.type() != CodeType.STRUCTURED);
        }

        public boolean hasExactCodes() {
            return !codes.isEmpty();
        }

        public boolean hasContentTerms() {
            return !contentTerms.isEmpty();
        }

        public boolean shouldBypassL2SemanticCache() {
            return codes.stream().anyMatch(c -> c.type() == CodeType.STRUCTURED || c.type() == CodeType.CLAUSE);
        }
    }
}
