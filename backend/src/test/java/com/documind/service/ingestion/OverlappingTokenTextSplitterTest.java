package com.documind.service.ingestion;

import com.documind.exception.DocumentExtractionErrorCode;
import com.documind.exception.DocumentExtractionException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OverlappingTokenTextSplitterTest {

    @Test
    void validatesConstructorAndBudgetGuardsAndEmptyInputs() {
        assertThatThrownBy(() -> new OverlappingTokenTextSplitter(31, 0, 10))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OverlappingTokenTextSplitter(64, -1, 10))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OverlappingTokenTextSplitter(64, 64, 10))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OverlappingTokenTextSplitter(64, 8, 0))
            .isInstanceOf(IllegalArgumentException.class);

        OverlappingTokenTextSplitter splitter = new OverlappingTokenTextSplitter(64, 16, 100);
        assertThatThrownBy(() -> splitter.splitTextWithBudget("hello", 7, 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> splitter.splitTextWithBudget("hello", 16, -1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> splitter.splitTextWithBudget("hello", 16, 16))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(splitter.splitText(null)).isEmpty();
        assertThat(splitter.splitText("   \n\t ")).isEmpty();
        assertThat(splitter.splitText("\u0000\u0007")).isEmpty();
        assertThat(OverlappingTokenTextSplitter.countCl100kTokens(null)).isZero();
        assertThat(OverlappingTokenTextSplitter.countCl100kTokens("")).isZero();
        assertThat(splitter.countTokens("Xin chào DocuMind")).isPositive();
    }

    @Test
    void splitsAtParagraphLineSentenceSpaceAndHardTokenBoundariesWithoutUtf8Corruption() {
        OverlappingTokenTextSplitter splitter = new OverlappingTokenTextSplitter(32, 4, 200);

        assertThat(splitter.splitTextWithBudget("Chính sách ngắn gọn.", 32, 4))
            .containsExactly("Chính sách ngắn gọn.");

        String paragraphDoc = "Đoạn thứ nhất nói về quy trình nghỉ phép năm cho toàn bộ nhân viên chính thức.\n\n"
            + "Đoạn thứ hai nói về chế độ bảo hiểm y tế bổ sung và phúc lợi hàng năm.";
        List<String> paraChunks = splitter.splitTextWithBudget(paragraphDoc, 24, 4);
        assertThat(paraChunks).hasSizeGreaterThanOrEqualTo(2);
        assertThat(paraChunks).allSatisfy(c -> assertThat(c).doesNotContain("\uFFFD"));

        String sentenceDoc = "Điều một quy định thời gian làm việc từ thứ hai đến thứ sáu. "
            + "Điều hai quy định chế độ làm việc linh hoạt cho khối kỹ thuật!\n"
            + "Điều ba bổ sung chính sách công tác phí nội địa và quốc tế.";
        List<String> sentChunks = splitter.splitTextWithBudget(sentenceDoc, 20, 4);
        assertThat(sentChunks).hasSizeGreaterThanOrEqualTo(2);

        // Multi-byte Vietnamese + emoji continuous string without whitespace forces hard token cut + UTF-8 edge guard
        String noWhitespace = "NguyễnÁnhDương🚀".repeat(12);
        List<String> hardCutChunks = splitter.splitTextWithBudget(noWhitespace, 10, 3);
        assertThat(hardCutChunks).hasSizeGreaterThan(2);
        assertThat(hardCutChunks).allSatisfy(c -> assertThat(c).doesNotContain("\uFFFD"));
    }

    @Test
    void enforcesMaxChunksLimitAndTrimsToTokenLimitCleanly() {
        OverlappingTokenTextSplitter cappedSplitter = new OverlappingTokenTextSplitter(32, 4, 2);
        String longText = "Chính sách bảo mật dữ liệu nội bộ áp dụng cho toàn doanh nghiệp. ".repeat(15);

        assertThatThrownBy(() -> cappedSplitter.splitText(longText))
            .isInstanceOf(DocumentExtractionException.class)
            .satisfies(ex -> assertThat(((DocumentExtractionException) ex).errorCode())
                .isEqualTo(DocumentExtractionErrorCode.EXTRACTION_LIMIT_EXCEEDED));

        assertThat(cappedSplitter.trimToTokenLimit(null, 5)).isEmpty();
        assertThat(cappedSplitter.trimToTokenLimit("", 5)).isEmpty();
        assertThat(cappedSplitter.trimToTokenLimit("hello", 0)).isEmpty();
        assertThat(cappedSplitter.trimToTokenLimit("ngắn", 20)).isEqualTo("ngắn");

        String trimmed = cappedSplitter.trimToTokenLimit("NguyễnÁnhDương🚀".repeat(5), 6);
        assertThat(trimmed).isNotBlank().doesNotContain("\uFFFD");
        assertThat(cappedSplitter.countTokens(trimmed)).isLessThanOrEqualTo(6);
    }
}
