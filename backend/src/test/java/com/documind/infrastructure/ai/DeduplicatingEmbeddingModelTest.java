package com.documind.infrastructure.ai;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DeduplicatingEmbeddingModelTest {

    @Test
    void deduplicatesBetweenEmbedStringAndSingleInstructionCallWithinThreadScopeAndMicroCache() {
        EmbeddingModel delegate = mock(EmbeddingModel.class);
        float[] vector = new float[]{0.25f, 0.75f};
        when(delegate.embed("Chính sách nghỉ phép năm")).thenReturn(vector);
        when(delegate.dimensions()).thenReturn(2);

        DeduplicatingEmbeddingModel model = new DeduplicatingEmbeddingModel(delegate, TimeUnit.SECONDS.toNanos(5), 256);

        try (DeduplicatingEmbeddingModel.Scope ignored = DeduplicatingEmbeddingModel.openScope()) {
            float[] first = model.embed("Chính sách nghỉ phép năm");
            first[0] = 99.0f; // Mutating caller array must not corrupt cached vector

            float[] second = model.embed("Chính sách nghỉ phép năm");
            EmbeddingResponse third = model.call(new EmbeddingRequest(List.of("Chính sách nghỉ phép năm"), null));

            assertThat(second).containsExactly(0.25f, 0.75f);
            assertThat(third.getResult().getOutput()).containsExactly(0.25f, 0.75f);
        }

        // Only 1 delegate HTTP embed call occurred across RagCacheService.lookupL2 + PgVectorStore.similaritySearch
        verify(delegate, times(1)).embed("Chính sách nghỉ phép năm");
        assertThat(model.dimensions()).isEqualTo(2);
    }

    @Test
    void bypassesBatchMultiInstructionRequestsAndRespectsMaxMicroCacheEntries() {
        AtomicInteger callCounter = new AtomicInteger();
        EmbeddingModel delegate = new EmbeddingModel() {
            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                callCounter.incrementAndGet();
                return new EmbeddingResponse(List.of(new Embedding(new float[]{1.0f}, 0), new Embedding(new float[]{2.0f}, 1)));
            }

            @Override
            public float[] embed(String text) {
                int idx = callCounter.incrementAndGet();
                return new float[]{idx};
            }

            @Override
            public float[] embed(Document document) {
                return new float[]{0.5f};
            }

            @Override
            public int dimensions() {
                return 1;
            }
        };

        DeduplicatingEmbeddingModel model = new DeduplicatingEmbeddingModel(delegate, TimeUnit.SECONDS.toNanos(5), 2);

        // Batch ingestion request (2 instructions) always goes straight to delegate
        EmbeddingRequest batchReq = new EmbeddingRequest(List.of("chunk-1", "chunk-2"), null);
        model.call(batchReq);
        model.call(batchReq);
        assertThat(callCounter.get()).isEqualTo(2);

        // Bounded micro-cache evicts when capacity=2 is exceeded
        model.embed("q1");
        model.embed("q2");
        model.embed("q3");
        assertThat(callCounter.get()).isEqualTo(5);

        // Immediate hit on q3 does not increment
        assertThat(model.embed("q3")).containsExactly(5.0f);
        assertThat(callCounter.get()).isEqualTo(5);
    }

    @Test
    void unwrapsNestedDecoratorsToExposeUnderlyingProviderClass() {
        EmbeddingModel root = mock(EmbeddingModel.class);
        DeduplicatingEmbeddingModel wrapped = new DeduplicatingEmbeddingModel(new DeduplicatingEmbeddingModel(root));

        assertThat(DeduplicatingEmbeddingModel.unwrap(wrapped)).isSameAs(root);
        assertThat(DeduplicatingEmbeddingModel.unwrap(root)).isSameAs(root);
    }
}
