package com.documind.service.ingestion;

import com.documind.exception.DocumentExtractionErrorCode;
import com.documind.exception.DocumentExtractionException;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocxDocumentExtractorTest {

    @TempDir
    Path tempDir;

    private static IngestionProperties defaultProps(int maxChars) {
        return new IngestionProperties(
            new IngestionProperties.ExtractionProperties(52_428_800L, maxChars, 0.01d, 50_000_000L, 1000L),
            IngestionProperties.ChunkingProperties.defaults(),
            IngestionProperties.WorkerProperties.defaults()
        );
    }

    private DocxDocumentExtractor extractor(int maxChars) {
        return new DocxDocumentExtractor(defaultProps(maxChars), new PlainTextSectionExtractor());
    }

    @Test
    void rejectsEmptyMissingCorruptAndSpoofedContainersWithStructuredErrorCodes() throws IOException {
        DocxDocumentExtractor ext = extractor(100_000);

        Path empty = tempDir.resolve("empty.docx");
        Files.write(empty, new byte[0]);
        assertExtractionError(() -> ext.extract(empty, null), DocumentExtractionErrorCode.EMPTY_DOCUMENT);

        Path missing = tempDir.resolve("missing.docx");
        assertExtractionError(() -> ext.extract(missing, "missing.docx"), DocumentExtractionErrorCode.CORRUPT_DOCUMENT);

        Path pdfHeader = tempDir.resolve("fake.docx");
        Files.writeString(pdfHeader, "%PDF-1.7 fake");
        assertExtractionError(() -> ext.extract(pdfHeader, "fake.docx"), DocumentExtractionErrorCode.UNSUPPORTED_FORMAT);

        Path rtfHeader = tempDir.resolve("rtf.docx");
        Files.writeString(rtfHeader, "{\\rtf1 hello}");
        assertExtractionError(() -> ext.extract(rtfHeader, "rtf.docx"), DocumentExtractionErrorCode.UNSUPPORTED_FORMAT);

        Path htmlHeader = tempDir.resolve("html.docx");
        Files.writeString(htmlHeader, "\uFEFF  <!DOCTYPE html><html></html>");
        assertExtractionError(() -> ext.extract(htmlHeader, "html.docx"), DocumentExtractionErrorCode.UNSUPPORTED_FORMAT);

        Path randomBytes = tempDir.resolve("garbage.docx");
        Files.write(randomBytes, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
        assertExtractionError(() -> ext.extract(randomBytes, "garbage.docx"), DocumentExtractionErrorCode.CORRUPT_DOCUMENT);

        // Plain ZIP without [Content_Types].xml -> CORRUPT_DOCUMENT
        Path plainZip = tempDir.resolve("plain.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(plainZip))) {
            zos.putNextEntry(new ZipEntry("hello.txt"));
            zos.write("hello".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertExtractionError(() -> ext.extract(plainZip, "plain.docx"), DocumentExtractionErrorCode.CORRUPT_DOCUMENT);

        // Valid OPC ZIP for Excel workbook (non-WordprocessingML) -> UNSUPPORTED_FORMAT
        Path xlsxZip = tempDir.resolve("workbook.docx");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(xlsxZip))) {
            writeEntry(zos, "[Content_Types].xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                </Types>
                """);
            writeEntry(zos, "_rels/.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>
                """);
            writeEntry(zos, "xl/workbook.xml", "<workbook/>");
        }
        assertExtractionError(() -> ext.extract(xlsxZip, "workbook.docx"), DocumentExtractionErrorCode.UNSUPPORTED_FORMAT);

        // Corrupt PKZIP (header matches PK\x03\x04 but truncated body)
        Path corruptZip = tempDir.resolve("corrupt-pk.docx");
        Files.write(corruptZip, new byte[]{0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00});
        assertExtractionError(() -> ext.extract(corruptZip, "corrupt.docx"), DocumentExtractionErrorCode.CORRUPT_DOCUMENT);
    }

    @Test
    void detectsOle2EncryptedAndUnencryptedLegacyContainers() throws IOException {
        DocxDocumentExtractor ext = extractor(100_000);

        Path encryptedOle2 = tempDir.resolve("encrypted.docx");
        try (POIFSFileSystem fs = new POIFSFileSystem()) {
            fs.createDocument(new ByteArrayInputStream(new byte[]{1, 2, 3}), "EncryptionInfo");
            try (var out = Files.newOutputStream(encryptedOle2)) {
                fs.writeFilesystem(out);
            }
        }
        assertExtractionError(() -> ext.extract(encryptedOle2, "encrypted.docx"), DocumentExtractionErrorCode.ENCRYPTED_DOCUMENT);

        Path legacyOle2 = tempDir.resolve("legacy.doc");
        try (POIFSFileSystem fs = new POIFSFileSystem()) {
            fs.createDocument(new ByteArrayInputStream(new byte[]{1, 2, 3}), "WordDocument");
            try (var out = Files.newOutputStream(legacyOle2)) {
                fs.writeFilesystem(out);
            }
        }
        assertExtractionError(() -> ext.extract(legacyOle2, "legacy.docx"), DocumentExtractionErrorCode.UNSUPPORTED_FORMAT);
    }

    @Test
    void extractsHeadingsNestedTablesOrphanHeadingsAndPlainFallbackAndEnforcesCharLimit() throws IOException {
        Path headingAndNestedTable = tempDir.resolve("structured.docx");
        String docXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Chương 1</w:t></w:r></w:p>
                <w:p><w:r><w:t>Nội dung mở đầu</w:t><w:br/><w:t>Dòng hai</w:t></w:r></w:p>
                <w:tbl>
                  <w:tr>
                    <w:tc>
                      <w:p><w:r><w:t>Ô cha</w:t></w:r></w:p>
                      <w:tbl><w:tr><w:tc><w:p><w:r><w:t>Ô lồng</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
                    </w:tc>
                    <w:tc><w:p><w:r><w:t>Giá trị</w:t></w:r></w:p></w:tc>
                  </w:tr>
                </w:tbl>
                <w:p><w:pPr><w:pStyle w:val="Heading2"/></w:pPr><w:r><w:t>Mục mồ côi</w:t></w:r></w:p>
              </w:body>
            </w:document>
            """;
        writeMinimalDocx(headingAndNestedTable, docXml);

        List<ExtractedSegment> segments = extractor(100_000).extract(headingAndNestedTable, "structured.docx");
        assertThat(segments).isNotEmpty();
        assertThat(segments.getFirst().sectionHeading()).isEqualTo("Chương 1");
        assertThat(segments.getFirst().content()).contains("Ô lồng").contains("Mục mồ côi");

        // Tight character cap triggers LimitExceededSaxException -> EXTRACTION_LIMIT_EXCEEDED
        assertExtractionError(() -> extractor(10).extract(headingAndNestedTable, "structured.docx"),
            DocumentExtractionErrorCode.EXTRACTION_LIMIT_EXCEEDED);

        // No heading tags -> delegates to PlainTextSectionExtractor
        Path noHeadingDocx = tempDir.resolve("plain-body.docx");
        String plainXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body><w:p><w:r><w:t>Chính sách bảo mật thông tin</w:t></w:r></w:p></w:body>
            </w:document>
            """;
        writeMinimalDocx(noHeadingDocx, plainXml);
        List<ExtractedSegment> plainSegments = extractor(100_000).extract(noHeadingDocx, "plain-body.docx");
        assertThat(plainSegments).isNotEmpty();

        // Empty body -> EMPTY_DOCUMENT
        Path emptyBodyDocx = tempDir.resolve("empty-body.docx");
        String emptyXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body><w:p/></w:body>
            </w:document>
            """;
        writeMinimalDocx(emptyBodyDocx, emptyXml);
        assertExtractionError(() -> extractor(100_000).extract(emptyBodyDocx, "empty-body.docx"),
            DocumentExtractionErrorCode.EMPTY_DOCUMENT);
    }

    private static void writeMinimalDocx(Path target, String documentXml) throws IOException {
        String contentTypes = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
              <Default Extension="xml" ContentType="application/xml"/>
              <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
            </Types>
            """;
        String rels = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
            </Relationships>
            """;
        String styles = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/></w:style>
              <w:style w:type="paragraph" w:styleId="Heading2"><w:name w:val="heading 2"/></w:style>
            </w:styles>
            """;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            writeEntry(zos, "[Content_Types].xml", contentTypes);
            writeEntry(zos, "_rels/.rels", rels);
            writeEntry(zos, "word/styles.xml", styles);
            writeEntry(zos, "word/document.xml", documentXml);
        }
        Files.write(target, baos.toByteArray());
    }

    private static void writeEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static void assertExtractionError(
        org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
        DocumentExtractionErrorCode expectedCode
    ) {
        assertThatThrownBy(call)
            .isInstanceOf(DocumentExtractionException.class)
            .satisfies(ex -> assertThat(((DocumentExtractionException) ex).errorCode()).isEqualTo(expectedCode));
    }
}
