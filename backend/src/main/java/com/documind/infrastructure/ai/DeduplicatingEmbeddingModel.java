package com.documind.infrastructure.ai;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Thread-safe {@link EmbeddingModel} decorator eliminating redundant {@code bge-m3} HTTP embedding
 * roundtrips within a single RAG turn (between L2 semantic cache lookup and {@code PgVectorStore}
 * similarity search) and across concurrent duplicate standalone questions within a short 5-second window.
 *
 * <p>Uses a reentrant {@link ThreadLocal} scope safe for Java 21 Virtual Threads plus a bounded
 * short-TTL micro-cache ({@code max = 256}, {@code TTL = 5s}), cloning cached vectors defensively on
 * every read and write.
 */
public class DeduplicatingEmbeddingModel implements EmbeddingModel {

    static final int MAX_MICRO_CACHE_ENTRIES = 256;
    static final long MICRO_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(5);

    private static final ThreadLocal<ScopeFrame> THREAD_SCOPE = new ThreadLocal<>();

    private final EmbeddingModel delegate;
    private final ConcurrentHashMap<String, MicroCacheEntry> microCache = new ConcurrentHashMap<>();
    private final long microCacheTtlNanos;
    private final int maxMicroCacheEntries;

    public DeduplicatingEmbeddingModel(EmbeddingModel delegate) {
        this(delegate, MICRO_CACHE_TTL_NANOS, MAX_MICRO_CACHE_ENTRIES);
    }

    DeduplicatingEmbeddingModel(EmbeddingModel delegate, long microCacheTtlNanos, int maxMicroCacheEntries) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.microCacheTtlNanos = Math.max(0L, microCacheTtlNanos);
        this.maxMicroCacheEntries = Math.max(1, maxMicroCacheEntries);
    }

    public EmbeddingModel delegate() {
        return delegate;
    }

    /**
     * Unwraps {@link DeduplicatingEmbeddingModel} layers to inspect the underlying provider bean.
     */
    public static EmbeddingModel unwrap(EmbeddingModel model) {
        EmbeddingModel current = model;
        while (current instanceof DeduplicatingEmbeddingModel wrapper) {
            current = wrapper.delegate();
        }
        return current;
    }

    /**
     * Opens a reentrant Virtual-Thread-local embedding memoization scope for the duration of a single
     * RAG turn; always close inside {@code try-with-resources}.
     */
    public static Scope openScope() {
        ScopeFrame existing = THREAD_SCOPE.get();
        if (existing != null) {
            existing.depth++;
            return () -> {
                if (--existing.depth <= 0) {
                    THREAD_SCOPE.remove();
                }
            };
        }
        ScopeFrame created = new ScopeFrame();
        THREAD_SCOPE.set(created);
        return () -> {
            if (--created.depth <= 0) {
                THREAD_SCOPE.remove();
            }
        };
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        if (request == null || request.getInstructions() == null || request.getInstructions().size() != 1
            || hasCustomOptions(request.getOptions())) {
            return delegate.call(request);
        }
        String text = request.getInstructions().getFirst();
        if (text == null) {
            return delegate.call(request);
        }
        float[] vector = getOrCompute(text, () -> {
            EmbeddingResponse response = delegate.call(request);
            if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                throw new IllegalStateException("Delegate EmbeddingModel returned an empty response");
            }
            return response.getResult().getOutput();
        });
        return new EmbeddingResponse(List.of(new Embedding(vector, 0)));
    }

    @Override
    public float[] embed(String text) {
        if (text == null) {
            return delegate.embed((String) null);
        }
        return getOrCompute(text, () -> delegate.embed(text));
    }

    @Override
    public float[] embed(Document document) {
        return delegate.embed(document);
    }

    @Override
    public int dimensions() {
        return delegate.dimensions();
    }

    private float[] getOrCompute(String text, Supplier<float[]> loader) {
        String key = sha256Hex(text);
        ScopeFrame frame = THREAD_SCOPE.get();
        if (frame != null) {
            float[] scopedHit = frame.vectors.get(key);
            if (scopedHit != null) {
                return scopedHit.clone();
            }
        }

        long nowNanos = System.nanoTime();
        MicroCacheEntry cached = microCache.get(key);
        if (cached != null) {
            if (cached.expiresAtNanos - nowNanos > 0L) {
                float[] copy = cached.vector.clone();
                if (frame != null) {
                    frame.vectors.put(key, copy);
                }
                return copy.clone();
            }
            microCache.remove(key, cached);
        }

        float[] computed = loader.get();
        if (computed == null || computed.length == 0) {
            return computed;
        }
        float[] canonical = computed.clone();
        if (frame != null) {
            frame.vectors.put(key, canonical);
        }
        if (microCacheTtlNanos > 0L) {
            putBoundedMicroCache(key, canonical, nowNanos + microCacheTtlNanos);
        }
        return canonical.clone();
    }

    private void putBoundedMicroCache(String key, float[] canonicalVector, long expiresAtNanos) {
        if (microCache.size() >= maxMicroCacheEntries) {
            long now = System.nanoTime();
            microCache.entrySet().removeIf(entry -> entry.getValue().expiresAtNanos - now <= 0L);
            if (microCache.size() >= maxMicroCacheEntries) {
                var iterator = microCache.keySet().iterator();
                while (microCache.size() >= maxMicroCacheEntries && iterator.hasNext()) {
                    microCache.remove(iterator.next());
                }
            }
        }
        microCache.put(key, new MicroCacheEntry(canonicalVector, expiresAtNanos));
    }

    private static boolean hasCustomOptions(EmbeddingOptions options) {
        if (options == null) {
            return false;
        }
        return (options.getModel() != null && !options.getModel().isBlank())
            || options.getDimensions() != null;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static final class ScopeFrame {
        private final Map<String, float[]> vectors = new HashMap<>(4);
        private int depth = 1;
    }

    private record MicroCacheEntry(float[] vector, long expiresAtNanos) {
    }
}
