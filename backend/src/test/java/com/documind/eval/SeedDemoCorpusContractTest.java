package com.documind.eval;

import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.Role;
import com.documind.eval.GoldenDatasetLoader.CorpusEntry;
import com.documind.eval.GoldenDatasetLoader.GoldenDataset;
import com.documind.support.SampleEnterpriseCorpusFactory;
import com.documind.support.SampleEnterpriseCorpusFactory.SampleDocumentSpec;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class SeedDemoCorpusContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void seedDemoManifestAndStaticCorpusMatchGoldenFactoryAndV3Seed() throws IOException {
        Path seedDir = resolveRepoPath("seed-demo");
        Path manifestPath = seedDir.resolve("manifest.json");
        Path corpusDir = seedDir.resolve("corpus");

        assertThat(manifestPath).exists();
        assertThat(corpusDir).isDirectory();

        SeedManifest manifest = objectMapper.readValue(Files.readString(manifestPath), SeedManifest.class);
        assertThat(manifest.version()).isEqualTo("1.0.0");

        Path v3SeedPath = resolveRepoPath("backend/src/main/resources/db/seed/V3__seed_dev_data.sql");
        assertThat(v3SeedPath).isRegularFile();
        String v3SeedSql = Files.readString(v3SeedPath);

        assertThat(manifest.departments()).containsExactlyInAnyOrder(
            new DepartmentSeed("IT", "Công nghệ Thông tin", SampleEnterpriseCorpusFactory.IT_DEPT_ID),
            new DepartmentSeed("HR", "Hành chính Nhân sự", SampleEnterpriseCorpusFactory.HR_DEPT_ID),
            new DepartmentSeed("SALES", "Kinh doanh & Phát triển Thị trường", SampleEnterpriseCorpusFactory.SALES_DEPT_ID)
        );
        for (DepartmentSeed dept : manifest.departments()) {
            assertThat(v3SeedSql)
                .contains(dept.id().toString())
                .contains("'" + dept.code() + "'")
                .contains("'" + dept.name() + "'");
        }

        assertThat(manifest.accounts()).containsExactlyInAnyOrder(
            new AccountSeed("admin@documind.ai", Role.SYSTEM_ADMIN.name(), "IT"),
            new AccountSeed("manager.hr@documind.ai", Role.DEPARTMENT_MANAGER.name(), "HR"),
            new AccountSeed("employee.sales@documind.ai", Role.STANDARD_EMPLOYEE.name(), "SALES")
        );
        for (AccountSeed account : manifest.accounts()) {
            assertThat(v3SeedSql)
                .contains("'" + account.email() + "'")
                .contains("'" + account.role() + "'");
        }

        List<SampleDocumentSpec> expectedSpecs = SampleEnterpriseCorpusFactory.buildGoldenEnterpriseCorpus();
        GoldenDataset goldenDataset = GoldenDatasetLoader.load(objectMapper);
        Map<String, CorpusEntry> goldenCorpusByFile = goldenDataset.corpus().stream()
            .collect(Collectors.toMap(CorpusEntry::filename, Function.identity()));

        assertThat(manifest.documents()).hasSameSizeAs(expectedSpecs);

        for (int i = 0; i < expectedSpecs.size(); i++) {
            SampleDocumentSpec spec = expectedSpecs.get(i);
            DocumentSeed doc = manifest.documents().get(i);
            CorpusEntry goldenEntry = goldenCorpusByFile.get(spec.filename());

            assertThat(goldenEntry).isNotNull();
            assertThat(doc.key()).isEqualTo(spec.key()).isEqualTo(goldenEntry.key());
            assertThat(doc.filename()).isEqualTo(spec.filename());
            assertThat(doc.mimeType()).isEqualTo(spec.mimeType());
            assertThat(doc.departmentCode()).isEqualTo(goldenEntry.dept());
            assertThat(doc.departmentId())
                .isEqualTo(spec.departmentId())
                .isEqualTo(SampleEnterpriseCorpusFactory.departmentIdForCode(doc.departmentCode()));
            assertThat(AccessLevel.valueOf(doc.accessLevel()))
                .isEqualTo(spec.accessLevel())
                .isEqualTo(AccessLevel.valueOf(goldenEntry.accessLevel()));
            assertThat(doc.pages()).isEqualTo(goldenEntry.pages());

            Path fileOnDisk = corpusDir.resolve(doc.filename());
            assertThat(fileOnDisk).isRegularFile();
            byte[] diskBytes = Files.readAllBytes(fileOnDisk);
            assertThat(diskBytes).isNotEmpty();

            String lower = doc.filename().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".pdf")) {
                assertThat(new String(diskBytes, 0, 5)).isEqualTo("%PDF-");
                List<String> diskPages = SampleEnterpriseCorpusFactory.extractPdfPagesText(diskBytes);
                List<String> expectedPages = SampleEnterpriseCorpusFactory.extractPdfPagesText(spec.content());
                assertThat(diskPages).isEqualTo(expectedPages);
                assertThat(doc.pages()).isEqualTo(expectedPages.size());
            } else if (lower.endsWith(".docx")) {
                assertThat(diskBytes[0]).isEqualTo((byte) 'P');
                assertThat(diskBytes[1]).isEqualTo((byte) 'K');
                SampleDocumentSpec diskSpec = new SampleDocumentSpec(
                    spec.key(), spec.filename(), spec.mimeType(), diskBytes, spec.departmentId(), spec.accessLevel()
                );
                assertThat(SampleEnterpriseCorpusFactory.extractPlainText(diskSpec))
                    .isEqualTo(SampleEnterpriseCorpusFactory.extractPlainText(spec));
            } else {
                assertThat(diskBytes).isEqualTo(spec.content());
            }
        }
    }

    private static Path resolveRepoPath(String relativeFromRoot) {
        Path fromBackendDir = Path.of("..").resolve(relativeFromRoot);
        if (Files.exists(fromBackendDir)) {
            return fromBackendDir;
        }
        return Path.of(relativeFromRoot);
    }

    record SeedManifest(
        String version,
        List<DepartmentSeed> departments,
        List<AccountSeed> accounts,
        List<DocumentSeed> documents
    ) {
    }

    record DepartmentSeed(String code, String name, UUID id) {
    }

    record AccountSeed(String email, String role, String departmentCode) {
    }

    record DocumentSeed(
        String key,
        String filename,
        String mimeType,
        String departmentCode,
        UUID departmentId,
        String accessLevel,
        Integer pages
    ) {
    }
}
