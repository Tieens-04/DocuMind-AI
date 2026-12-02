package com.documind.service.rag;

import com.documind.service.rag.HybridQueryParser.ParsedHybridQuery;
import org.junit.jupiter.api.Test;

import java.text.Normalizer;

import static org.assertj.core.api.Assertions.assertThat;

class HybridQueryParserTest {

    @Test
    void extractsStructuredCodesStandardCodesAndSpecificClausesWithoutDuplicates() {
        ParsedHybridQuery parsed = HybridQueryParser.parse(
            "Theo QĐ-HR-2026/08, sop-it-2026 và SOP-IT-2026, Điều 4.2 quy định xóa dữ liệu theo NIST SP 800-88 và ISO/IEC 27001 ra sao?"
        );

        assertThat(parsed.hasExactCodes()).isTrue();
        assertThat(parsed.hasStructuredCodes()).isTrue();
        assertThat(parsed.hasScopedCodes()).isTrue();
        assertThat(parsed.shouldBypassL2SemanticCache()).isTrue();
        assertThat(parsed.structuredCodes())
            .containsExactly("QĐ-HR-2026/08", "sop-it-2026");
        assertThat(parsed.scopedCodes())
            .containsExactly("NIST SP 800-88", "ISO/IEC 27001", "Điều 4.2");
        assertThat(parsed.exactCodes())
            .containsExactly("QĐ-HR-2026/08", "sop-it-2026", "NIST SP 800-88", "ISO/IEC 27001", "Điều 4.2");
        assertThat(parsed.hasContentTerms()).isTrue();
        assertThat(parsed.contentTerms())
            .contains("quy", "định", "xóa", "dữ", "liệu")
            .doesNotContain("theo", "và", "ra", "sao");
    }

    @Test
    void ignoresDatesPlainNumbersGenericChaptersAndPureLetterHyphenations() {
        ParsedHybridQuery parsed = HybridQueryParser.parse(
            "Before 31/03 and 2026-2027 in Chương 1 or Section 1, co-worker leave is 14 days under Clause 2.1 and RFC 9110."
        );

        assertThat(parsed.structuredCodes()).isEmpty();
        assertThat(parsed.scopedCodes()).containsExactly("RFC 9110", "Clause 2.1");
        assertThat(parsed.shouldBypassL2SemanticCache()).isTrue();
        assertThat(parsed.contentTerms())
            .contains("leave", "14", "days")
            .doesNotContain("before", "and", "in", "or", "is");
    }

    @Test
    void rejectsShortTwoSegmentFalsePositivesBareClausesAndHandlesNfdCaseAndCodeCap() {
        ParsedHybridQuery falsePositives = HybridQueryParser.parse(
            "COVID-19, GPT-4, UTF-8, Severity-1, KPI_HR_TOPIC_1, Điều 1 và Điều 4 Bộ luật Lao động quy định gì?"
        );
        assertThat(falsePositives.hasExactCodes()).isFalse();
        assertThat(falsePositives.shouldBypassL2SemanticCache()).isFalse();

        String nfdClause = Normalizer.normalize(
            "Theo điều 4.2, Khoản 3, Phụ lục 1.2 và ISO 27001:2022.",
            Normalizer.Form.NFD
        );
        ParsedHybridQuery nfdParsed = HybridQueryParser.parse(nfdClause);
        assertThat(nfdParsed.structuredCodes()).isEmpty();
        assertThat(nfdParsed.scopedCodes())
            .containsExactly("ISO 27001:2022", "điều 4.2", "Khoản 3", "Phụ lục 1.2");
        assertThat(nfdParsed.shouldBypassL2SemanticCache()).isTrue();

        ParsedHybridQuery standardOnly = HybridQueryParser.parse("Kiểm tra tiêu chuẩn ISO 27001:2022.");
        assertThat(standardOnly.scopedCodes()).containsExactly("ISO 27001:2022");
        assertThat(standardOnly.shouldBypassL2SemanticCache()).isFalse();

        StringBuilder manyCodes = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            manyCodes.append("SOP-IT-202").append(i).append(' ');
        }
        ParsedHybridQuery cappedCodes = HybridQueryParser.parse(manyCodes.toString());
        assertThat(cappedCodes.codes()).hasSize(HybridQueryParser.MAX_EXACT_CODES);
    }

    @Test
    void filtersVietnameseAndEnglishStopwordsAndCapsContentTerms() {
        ParsedHybridQuery empty = HybridQueryParser.parse("   ");
        assertThat(empty.hasExactCodes()).isFalse();
        assertThat(empty.hasContentTerms()).isFalse();

        ParsedHybridQuery nullQuery = HybridQueryParser.parse(null);
        assertThat(nullQuery.exactCodes()).isEmpty();
        assertThat(nullQuery.contentTerms()).isEmpty();

        StringBuilder manyTerms = new StringBuilder();
        for (int i = 1; i <= 35; i++) {
            manyTerms.append("keyword").append(i).append(' ');
        }
        ParsedHybridQuery capped = HybridQueryParser.parse(manyTerms.toString());
        assertThat(capped.exactCodes()).isEmpty();
        assertThat(capped.contentTerms()).hasSize(24);
        assertThat(capped.contentTerms().getFirst()).isEqualTo("keyword1");
    }
}
