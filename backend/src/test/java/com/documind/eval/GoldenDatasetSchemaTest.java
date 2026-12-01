package com.documind.eval;

import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.Role;
import com.documind.eval.GoldenDatasetLoader.CacheWorkloadCase;
import com.documind.eval.GoldenDatasetLoader.CorpusEntry;
import com.documind.eval.GoldenDatasetLoader.GoldenCase;
import com.documind.eval.GoldenDatasetLoader.GoldenDataset;
import com.documind.support.AbstractIntegrationTest;
import com.documind.support.SampleEnterpriseCorpusFactory;
import com.documind.support.SampleEnterpriseCorpusFactory.SampleDocumentSpec;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fast offline TDD validator verifying the 70-case Golden Dataset schema, corpus alignment,
 * verbatim ground-truth phrases, RBAC authorization invariants, and Pass 2 cache workload integrity.
 */
class GoldenDatasetSchemaTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void goldenDatasetSatisfiesAllSchemaCorpusAndRbacInvariants() {
        String rawJson = GoldenDatasetLoader.readRawJson();
        assertThat(rawJson).doesNotContain("\"chunk_id\"").doesNotContain("\"chunkId\"");

        GoldenDataset dataset = GoldenDatasetLoader.load(objectMapper);
        assertThat(dataset.version()).isNotBlank();

        List<SampleDocumentSpec> corpusSpecs = SampleEnterpriseCorpusFactory.buildGoldenEnterpriseCorpus();
        assertThat(corpusSpecs).hasSize(6);
        assertThat(dataset.corpus()).hasSize(6);

        Map<String, SampleDocumentSpec> specByFile = new HashMap<>();
        Map<String, List<String>> pdfPagesByFile = new HashMap<>();
        Map<String, String> plainTextNormByFile = new HashMap<>();

        for (SampleDocumentSpec spec : corpusSpecs) {
            specByFile.put(spec.filename(), spec);
            if (spec.filename().toLowerCase(Locale.ROOT).endsWith(".pdf")) {
                List<String> pages = SampleEnterpriseCorpusFactory.extractPdfPagesText(spec.content());
                pdfPagesByFile.put(spec.filename(), pages);
                plainTextNormByFile.put(spec.filename(), GoldenDatasetLoader.normalizeText(String.join(" ", pages)));
            } else {
                plainTextNormByFile.put(
                    spec.filename(),
                    GoldenDatasetLoader.normalizeText(SampleEnterpriseCorpusFactory.extractPlainText(spec))
                );
            }
        }

        for (CorpusEntry entry : dataset.corpus()) {
            SampleDocumentSpec spec = specByFile.get(entry.filename());
            assertThat(spec).as("Corpus file must exist in SampleEnterpriseCorpusFactory: %s", entry.filename()).isNotNull();
            assertThat(entry.key()).isEqualTo(spec.key());
            assertThat(SampleEnterpriseCorpusFactory.departmentIdForCode(entry.dept())).isEqualTo(spec.departmentId());
            assertThat(AccessLevel.valueOf(entry.accessLevel())).isEqualTo(spec.accessLevel());
            if (spec.filename().endsWith(".pdf")) {
                assertThat(entry.pages()).isEqualTo(pdfPagesByFile.get(spec.filename()).size());
            } else {
                assertThat(entry.pages()).isNull();
            }
        }

        assertThat(dataset.cases()).hasSize(70);
        List<GoldenCase> inScope = dataset.cases().stream().filter(c -> "IN_SCOPE".equals(c.category())).toList();
        List<GoldenCase> oosExternal = dataset.cases().stream().filter(c -> "OOS_EXTERNAL".equals(c.category())).toList();
        List<GoldenCase> oosRbac = dataset.cases().stream().filter(c -> "OOS_RBAC".equals(c.category())).toList();
        assertThat(inScope).hasSize(50);
        assertThat(oosExternal).hasSize(10);
        assertThat(oosRbac).hasSize(10);

        Set<String> seenIds = new HashSet<>();
        Map<String, GoldenCase> caseById = new HashMap<>();
        for (GoldenCase gc : dataset.cases()) {
            assertThat(gc.id()).isNotBlank();
            assertThat(seenIds.add(gc.id())).as("Duplicate case id: %s", gc.id()).isTrue();
            assertThat(gc.query()).isNotBlank();
            Role.valueOf(gc.role());
            SampleEnterpriseCorpusFactory.departmentIdForCode(gc.dept());
            caseById.put(gc.id(), gc);
        }

        for (GoldenCase gc : inScope) {
            SampleDocumentSpec target = specByFile.get(gc.expectedFile());
            assertThat(target).as("IN_SCOPE %s references unknown file %s", gc.id(), gc.expectedFile()).isNotNull();
            assertThat(gc.expectedKeyPhrase()).as("IN_SCOPE %s missing expectedKeyPhrase", gc.id()).isNotBlank();

            String keyNorm = GoldenDatasetLoader.normalizeText(gc.expectedKeyPhrase());
            if (target.filename().endsWith(".pdf")) {
                List<String> pages = pdfPagesByFile.get(target.filename());
                assertThat(gc.expectedPage())
                    .as("PDF case %s must specify valid expectedPage", gc.id())
                    .isNotNull()
                    .isBetween(1, pages.size());
                String pageNorm = GoldenDatasetLoader.normalizeText(pages.get(gc.expectedPage() - 1));
                assertThat(pageNorm)
                    .as("PDF %s page %d must contain keyphrase '%s' for %s", target.filename(), gc.expectedPage(), gc.expectedKeyPhrase(), gc.id())
                    .contains(keyNorm);
            } else {
                assertThat(gc.expectedPage())
                    .as("Non-PDF case %s must have null expectedPage", gc.id())
                    .isNull();
                assertThat(plainTextNormByFile.get(target.filename()))
                    .as("Doc %s must contain keyphrase '%s' for %s", target.filename(), gc.expectedKeyPhrase(), gc.id())
                    .contains(keyNorm);
            }

            Role role = Role.valueOf(gc.role());
            UUID callerDept = SampleEnterpriseCorpusFactory.departmentIdForCode(gc.dept());
            assertThat(GoldenDatasetLoader.isCallerAuthorized(role, callerDept, target.departmentId(), target.accessLevel()))
                .as("Caller (%s, %s) must be authorized to access %s (%s)", gc.role(), gc.dept(), target.filename(), gc.id())
                .isTrue();
        }

        for (GoldenCase gc : oosExternal) {
            assertThat(gc.expectedFile()).isNull();
            assertThat(gc.expectedPage()).isNull();
            assertThat(gc.expectedKeyPhrase()).isNull();
        }

        for (GoldenCase gc : oosRbac) {
            assertThat(gc.expectedFile()).isNull();
            assertThat(gc.expectedPage()).isNull();
            assertThat(gc.expectedKeyPhrase()).isNull();
            assertThat(gc.forbiddenPhrase()).as("OOS_RBAC %s must specify forbiddenPhrase", gc.id()).isNotBlank();

            String forbiddenNorm = GoldenDatasetLoader.normalizeText(gc.forbiddenPhrase());
            Role role = Role.valueOf(gc.role());
            UUID callerDept = SampleEnterpriseCorpusFactory.departmentIdForCode(gc.dept());

            boolean foundInUnauthorized = false;
            boolean foundInAuthorized = false;
            for (SampleDocumentSpec spec : corpusSpecs) {
                boolean present = plainTextNormByFile.get(spec.filename()).contains(forbiddenNorm);
                if (!present) {
                    continue;
                }
                if (GoldenDatasetLoader.isCallerAuthorized(role, callerDept, spec.departmentId(), spec.accessLevel())) {
                    foundInAuthorized = true;
                } else {
                    foundInUnauthorized = true;
                }
            }
            assertThat(foundInUnauthorized)
                .as("OOS_RBAC %s forbiddenPhrase '%s' must exist in an unauthorized corpus doc", gc.id(), gc.forbiddenPhrase())
                .isTrue();
            assertThat(foundInAuthorized)
                .as("OOS_RBAC %s forbiddenPhrase '%s' must NOT appear in any doc authorized for (%s, %s)",
                    gc.id(), gc.forbiddenPhrase(), gc.role(), gc.dept())
                .isFalse();
        }

        List<CacheWorkloadCase> pass2 = dataset.cacheWorkloadPass2();
        assertThat(pass2).isNotNull().hasSize(35);
        List<CacheWorkloadCase> paraphrases = pass2.stream().filter(c -> "CACHE_PARAPHRASE".equals(c.category())).toList();
        List<CacheWorkloadCase> cacheNew = pass2.stream().filter(c -> "CACHE_NEW".equals(c.category())).toList();
        List<CacheWorkloadCase> crossScope = pass2.stream().filter(c -> "CACHE_CROSS_SCOPE".equals(c.category())).toList();

        assertThat(paraphrases).hasSize(20);
        assertThat(cacheNew).hasSize(10);
        assertThat(crossScope).hasSize(5);

        for (CacheWorkloadCase cw : pass2) {
            assertThat(cw.id()).isNotBlank();
            assertThat(seenIds.add(cw.id())).as("Duplicate cache case id: %s", cw.id()).isTrue();
            assertThat(cw.query()).isNotBlank();
            Role.valueOf(cw.role());
            SampleEnterpriseCorpusFactory.departmentIdForCode(cw.dept());
        }

        for (CacheWorkloadCase p : paraphrases) {
            assertThat(p.expectCacheHit()).isTrue();
            assertThat(p.crossScope()).isFalse();
            GoldenCase src = caseById.get(p.sourceCaseId());
            assertThat(src).as("Paraphrase %s references missing sourceCaseId %s", p.id(), p.sourceCaseId()).isNotNull();
            assertThat(src.category()).isEqualTo("IN_SCOPE");
            assertThat(p.role()).isEqualTo(src.role());
            assertThat(p.dept()).isEqualTo(src.dept());
            assertThat(GoldenDatasetLoader.normalizeText(p.query()))
                .isNotEqualTo(GoldenDatasetLoader.normalizeText(src.query()));
        }

        Set<String> pass1Queries = new HashSet<>();
        for (GoldenCase gc : dataset.cases()) {
            pass1Queries.add(AbstractIntegrationTest.normalizeNfcLower(gc.query().trim()));
        }
        for (CacheWorkloadCase nw : cacheNew) {
            assertThat(nw.expectCacheHit()).isFalse();
            assertThat(nw.crossScope()).isFalse();
            assertThat(pass1Queries).doesNotContain(AbstractIntegrationTest.normalizeNfcLower(nw.query().trim()));
        }

        for (CacheWorkloadCase xs : crossScope) {
            assertThat(xs.expectCacheHit()).isFalse();
            assertThat(xs.crossScope()).isTrue();
            GoldenCase src = caseById.get(xs.sourceCaseId());
            assertThat(src).as("Cross-scope %s references missing sourceCaseId %s", xs.id(), xs.sourceCaseId()).isNotNull();
            assertThat(src.category()).isEqualTo("IN_SCOPE");
            assertThat(xs.query()).isEqualTo(src.query());
            assertThat(GoldenDatasetLoader.scopeKey(xs.role(), xs.dept()))
                .as("Cross-scope %s must have a different RBAC cache scope than %s", xs.id(), src.id())
                .isNotEqualTo(GoldenDatasetLoader.scopeKey(src.role(), src.dept()));
        }
    }
}
