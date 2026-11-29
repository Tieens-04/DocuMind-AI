package com.documind.service.ingestion;

import com.documind.exception.DocumentExtractionErrorCode;
import com.documind.exception.DocumentExtractionException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PdfDocumentExtractorTest {

    @TempDir
    Path tempDir;

    private static IngestionProperties props(int maxChars) {
        return new IngestionProperties(
            new IngestionProperties.ExtractionProperties(52_428_800L, maxChars, 0.01d, 50_000_000L, 1000L),
            IngestionProperties.ChunkingProperties.defaults(),
            IngestionProperties.WorkerProperties.defaults()
        );
    }

    @Test
    void rejectsInvalidConcurrencyEmptyZeroPageCorruptEncryptedAndScannedPdfs() throws IOException {
        assertThatThrownBy(() -> new PdfDocumentExtractor(props(100_000), null, 0))
            .isInstanceOf(IllegalArgumentException.class);

        PdfDocumentExtractor ext = new PdfDocumentExtractor(props(100_000));

        Path emptyFile = tempDir.resolve("empty.pdf");
        Files.write(emptyFile, new byte[0]);
        assertCode(() -> ext.extract(emptyFile, "  "), DocumentExtractionErrorCode.EMPTY_DOCUMENT);

        Path missingFile = tempDir.resolve("missing.pdf");
        assertCode(() -> ext.extract(missingFile, "missing.pdf"), DocumentExtractionErrorCode.CORRUPT_DOCUMENT);

        Path corruptFile = tempDir.resolve("corrupt.pdf");
        Files.writeString(corruptFile, "%PDF-1.7\ncorrupt-body");
        assertCode(() -> ext.extract(corruptFile, "corrupt.pdf"), DocumentExtractionErrorCode.CORRUPT_DOCUMENT);

        Path zeroPages = tempDir.resolve("zero.pdf");
        try (PDDocument doc = new PDDocument()) {
            doc.save(zeroPages.toFile());
        }
        assertCode(() -> ext.extract(zeroPages, "zero.pdf"), DocumentExtractionErrorCode.EMPTY_DOCUMENT);

        Path encrypted = tempDir.resolve("encrypted.pdf");
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner", "user", new AccessPermission());
            doc.protect(policy);
            doc.save(encrypted.toFile());
        }
        assertCode(() -> ext.extract(encrypted, "encrypted.pdf"), DocumentExtractionErrorCode.ENCRYPTED_DOCUMENT);

        Path blankPage = tempDir.resolve("scanned.pdf");
        writeTwoPagePdf(blankPage, null, null);
        assertCode(() -> ext.extract(blankPage, "scanned.pdf"), DocumentExtractionErrorCode.NO_EXTRACTABLE_TEXT);
    }

    @Test
    void fallsBackFromTier1FailureToTier2StripperAndTier3TikaPageSaxAndEnforcesCharCaps() throws IOException {
        Path twoPagePdf = tempDir.resolve("two-page.pdf");
        writeTwoPagePdf(twoPagePdf, "Page one policy", "Page two policy");

        // 1. Tier-1 throws RuntimeException -> Tier-2 rescues all pages
        PdfDocumentExtractor tier1Fails = new PdfDocumentExtractor(props(100_000), p -> {
            throw new IllegalStateException("tier1 failure");
        });
        List<ExtractedSegment> rescued = tier1Fails.extract(twoPagePdf, "two-page.pdf");
        assertThat(rescued).extracting(ExtractedSegment::pageNumber).containsExactly(1, 2);

        // 2. Tier-1 returns empty and Tier-2 stripper throws IOException -> Tier-3 Tika SAX rescues pages
        PdfDocumentExtractor tier3Fallback = new PdfDocumentExtractor(
            props(100_000),
            p -> Map.of(),
            2,
            () -> (doc, pageNum) -> {
                throw new IOException("stripper failed");
            }
        );
        List<ExtractedSegment> tier3Segments = tier3Fallback.extract(twoPagePdf, "two-page.pdf");
        assertThat(tier3Segments).isNotEmpty();

        // 3. Tier-3 hits char budget -> EXTRACTION_LIMIT_EXCEEDED
        PdfDocumentExtractor tightTier3 = new PdfDocumentExtractor(
            props(5),
            p -> Map.of(),
            2,
            () -> (doc, pageNum) -> {
                throw new IOException("stripper failed");
            }
        );
        assertCode(() -> tightTier3.extract(twoPagePdf, "two-page.pdf"), DocumentExtractionErrorCode.EXTRACTION_LIMIT_EXCEEDED);

        // 4. Raw page > maxChars * 4 triggers EXTRACTION_LIMIT_EXCEEDED in Tier-1
        PdfDocumentExtractor rawLimitExt = new PdfDocumentExtractor(props(5), p -> Map.of(1, "x".repeat(25)));
        assertCode(() -> rawLimitExt.extract(twoPagePdf, "two-page.pdf"), DocumentExtractionErrorCode.EXTRACTION_LIMIT_EXCEEDED);

        // 5. Cumulative budget exceeded across pages
        PdfDocumentExtractor cumulativeLimitExt = new PdfDocumentExtractor(
            props(10),
            p -> Map.of(1, "123456", 2, "123456")
        );
        assertCode(() -> cumulativeLimitExt.extract(twoPagePdf, "two-page.pdf"), DocumentExtractionErrorCode.EXTRACTION_LIMIT_EXCEEDED);
    }

    private static void writeTwoPagePdf(Path target, String page1Text, String page2Text) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (String text : new String[]{page1Text, page2Text}) {
                PDPage page = new PDPage();
                doc.addPage(page);
                if (text != null) {
                    try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                        cs.beginText();
                        cs.setFont(font, 12);
                        cs.newLineAtOffset(50, 700);
                        cs.showText(text);
                        cs.endText();
                    }
                }
            }
            doc.save(target.toFile());
        }
    }

    private static void assertCode(
        org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
        DocumentExtractionErrorCode expected
    ) {
        assertThatThrownBy(call)
            .isInstanceOf(DocumentExtractionException.class)
            .satisfies(ex -> assertThat(((DocumentExtractionException) ex).errorCode()).isEqualTo(expected));
    }
}
