package com.documind.integration;

import com.documind.controller.dto.ChatAskResponse;
import com.documind.controller.dto.CitationDto;
import com.documind.domain.enums.CacheTier;
import com.documind.eval.GoldenDatasetLoader.GoldenCase;
import com.documind.integration.GoldenDatasetKpiBenchmarkTest.TierCounter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Offline unit regression tests for DA-27 benchmark scoring and cache-tier accounting helpers.
 */
class GoldenDatasetKpiBenchmarkUnitTest {

    @Test
    void findMatchingCitationRank_matchesPerChunkNotWholeSystemPrompt() {
        GoldenCase gc = new GoldenCase(
            "IN-TEST-1", "IN_SCOPE", "STANDARD_EMPLOYEE", "HR",
            "What is the rule?", "doc.pdf", 1, "alpha-secret", null
        );
        CitationDto c1 = new CitationDto(UUID.randomUUID(), 1, "doc.pdf", 1, null, 0.85d, "short excerpt one", null);
        CitationDto c2 = new CitationDto(UUID.randomUUID(), 1, "doc.pdf", 1, null, 0.82d, "short excerpt two", null);
        ChatAskResponse response = new ChatAskResponse(
            UUID.randomUUID(), UUID.randomUUID(), null, "Answer", false,
            List.of(c1, c2), "ollama", false, CacheTier.NONE, 10, 5, 100L
        );
        String prompt = """
            <context>
            <document index="1" file_name="doc.pdf" location="Trang 1" citation="[Nguồn: doc.pdf - Trang 1]">
            unrelated chunk text on page 1
            </document>
            <document index="2" file_name="doc.pdf" location="Trang 1" citation="[Nguồn: doc.pdf - Trang 1]">
            contains alpha-secret verbatim in second chunk
            </document>
            </context>
            """;

        int rank = GoldenDatasetKpiBenchmarkTest.findMatchingCitationRank(gc, response, prompt);
        assertThat(rank).isEqualTo(2);
    }

    @Test
    void findMatchingCitationRank_returnsZeroWhenKeyphraseOnlyInOtherFileBlock() {
        GoldenCase gc = new GoldenCase(
            "IN-TEST-2", "IN_SCOPE", "STANDARD_EMPLOYEE", "IT",
            "What is the rule?", "doc.md", null, "alpha-secret", null
        );
        CitationDto c1 = new CitationDto(UUID.randomUUID(), 1, "doc.md", null, "Intro", 0.85d, "intro excerpt", null);
        CitationDto c2 = new CitationDto(UUID.randomUUID(), 1, "other.md", null, "Other", 0.82d, "other excerpt", null);
        ChatAskResponse response = new ChatAskResponse(
            UUID.randomUUID(), UUID.randomUUID(), null, "Answer", false,
            List.of(c1, c2), "ollama", false, CacheTier.NONE, 10, 5, 100L
        );
        String prompt = """
            <context>
            <document index="1" file_name="doc.md" location="Mục Intro" citation="[Nguồn: doc.md - Mục Intro]">
            unrelated doc.md chunk
            </document>
            <document index="2" file_name="other.md" location="Mục Other" citation="[Nguồn: other.md - Mục Other]">
            contains alpha-secret in another file
            </document>
            </context>
            """;

        int rank = GoldenDatasetKpiBenchmarkTest.findMatchingCitationRank(gc, response, prompt);
        assertThat(rank).isZero();
    }

    @Test
    void findMatchingCitationRank_stillMatchesViaCitationExcerpt() {
        GoldenCase gc = new GoldenCase(
            "IN-TEST-3", "IN_SCOPE", "STANDARD_EMPLOYEE", "HR",
            "What is the rule?", "doc.pdf", 2, "alpha-secret", null
        );
        CitationDto c1 = new CitationDto(UUID.randomUUID(), 1, "doc.pdf", 2, null, 0.88d, "contains alpha-secret in excerpt", null);
        ChatAskResponse response = new ChatAskResponse(
            UUID.randomUUID(), UUID.randomUUID(), null, "Answer", false,
            List.of(c1), "ollama", false, CacheTier.NONE, 10, 5, 100L
        );

        int rank = GoldenDatasetKpiBenchmarkTest.findMatchingCitationRank(gc, response, "");
        assertThat(rank).isEqualTo(1);
    }

    @Test
    void tierCounter_recordsActualL1L2NoneAndTotals() {
        TierCounter counter = new TierCounter();
        counter.record(askResponseWithTier(CacheTier.L1));
        counter.record(askResponseWithTier(CacheTier.L2));
        counter.record(askResponseWithTier(CacheTier.L2));
        counter.record(askResponseWithTier(CacheTier.NONE));
        counter.record(askResponseWithTier(null));

        assertThat(counter.l1()).isEqualTo(1);
        assertThat(counter.l2()).isEqualTo(2);
        assertThat(counter.none()).isEqualTo(2);
        assertThat(counter.hits()).isEqualTo(3);
        assertThat(counter.total()).isEqualTo(5);
    }

    private static ChatAskResponse askResponseWithTier(CacheTier tier) {
        return new ChatAskResponse(
            UUID.randomUUID(), UUID.randomUUID(), null, "Answer", false,
            List.of(), "ollama", tier != null && tier != CacheTier.NONE, tier, 10, 5, 50L
        );
    }
}
