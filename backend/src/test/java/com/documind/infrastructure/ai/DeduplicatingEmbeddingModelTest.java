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

    @Test
    void handlesReentrantScopeCustomOptionsNullInputsEmptyOutputsAndTtlExpiry() throws InterruptedException {
        EmbeddingModel delegate = mock(EmbeddingModel.class);
        DeduplicatingEmbeddingModel model = new DeduplicatingEmbeddingModel(delegate, TimeUnit.MILLISECONDS.toNanos(25), 2);

        try (DeduplicatingEmbeddingModel.Scope outer = DeduplicatingEmbeddingModel.openScope();
             DeduplicatingEmbeddingModel.Scope inner = DeduplicatingEmbeddingModel.openScope()) {
            when(delegate.embed("scoped-q")).thenReturn(new float[]{0.5f, 0.5f});
            assertThat(model.embed("scoped-q")).containsExactly(0.5f, 0.5f);
            assertThat(model.embed("scoped-q")).containsExactly(0.5f, 0.5f);
        }
        verify(delegate, times(1)).embed("scoped-q");

        // Wait for 25ms micro-cache TTL expiry without active thread scope
        Thread.sleep(60L);
        when(delegate.embed("scoped-q")).thenReturn(new float[]{0.6f, 0.4f});
        assertThat(model.embed("scoped-q")).containsExactly(0.6f, 0.4f);
        verify(delegate, times(2)).embed("scoped-q");

        // Null / custom options / Document delegation bypasses memoization
        assertThat(model.call(null)).isNull();
        EmbeddingRequest nullTextReq = new EmbeddingRequest(java.util.Collections.singletonList(null), null);
        org.springframework.ai.embedding.EmbeddingOptions customOpts =
            mock(org.springframework.ai.embedding.EmbeddingOptions.class);
        when(customOpts.getModel()).thenReturn("bge-m3-custom");
        EmbeddingRequest customOptsReq = new EmbeddingRequest(List.of("hello"), customOpts);
        org.springframework.ai.embedding.EmbeddingOptions dimOpts =
            mock(org.springframework.ai.embedding.EmbeddingOptions.class);
        when(dimOpts.getModel()).thenReturn("   ");
        when(dimOpts.getDimensions()).thenReturn(1024);
        EmbeddingRequest dimOptsReq = new EmbeddingRequest(List.of("hello-dim"), dimOpts);

        EmbeddingResponse bypassResp = new EmbeddingResponse(List.of(new Embedding(new float[]{0.2f}, 0)));
        when(delegate.call(nullTextReq)).thenReturn(bypassResp);
        when(delegate.call(customOptsReq)).thenReturn(bypassResp);
        when(delegate.call(dimOptsReq)).thenReturn(bypassResp);

        assertThat(model.call(nullTextReq)).isSameAs(bypassResp);
        assertThat(model.call(customOptsReq)).isSameAs(bypassResp);
        assertThat(model.call(dimOptsReq)).isSameAs(bypassResp);
        verify(delegate).call(nullTextReq);
        verify(delegate).call(customOptsReq);
        verify(delegate).call(dimOptsReq);

        when(delegate.embed((String) null)).thenReturn(new float[0]);
        assertThat(model.embed((String) null)).isEmpty();
        Document doc = new Document("doc content");
        when(delegate.embed(doc)).thenReturn(new float[]{0.9f});
        assertThat(model.embed(doc)).containsExactly(0.9f);

        // Empty/null delegate response throws IllegalStateException
        EmbeddingRequest emptyRespReq = new EmbeddingRequest(List.of("empty-resp"), null);
        when(delegate.call(emptyRespReq)).thenReturn(null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> model.call(emptyRespReq))
            .isInstanceOf(IllegalStateException.class);

        // Empty float[] from embed is not cached
        when(delegate.embed("empty-vec")).thenReturn(new float[0]);
        assertThat(model.embed("empty-vec")).isEmpty();
        assertThat(model.embed("empty-vec")).isEmpty();
        verify(delegate, times(2)).embed("empty-vec");

        // TTL=0 disables micro-cache while thread scope still works
        DeduplicatingEmbeddingModel noTtl = new DeduplicatingEmbeddingModel(delegate, 0L, 1);
        when(delegate.embed("no-ttl")).thenReturn(new float[]{1.0f});
        assertThat(noTtl.embed("no-ttl")).containsExactly(1.0f);
        assertThat(noTtl.embed("no-ttl")).containsExactly(1.0f);
        verify(delegate, times(2)).embed("no-ttl");
    }
}
