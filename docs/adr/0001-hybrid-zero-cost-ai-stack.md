# ADR-0001: Hybrid `$0` AI Stack (`bge-m3` Local + Groq Primary + Gemini Fallback)

- **Status:** Accepted
- **Date:** 2026-12-03
- **Deciders:** DocuMind AI Engineering

## Context

DocuMind AI requires:
1. Multilingual (Vietnamese and English) dense vector embeddings (`1024` dimensions) for enterprise policy documents (`PDF`, `DOCX`, `TXT`, `MD`).
2. High-speed, low-TTFT chat completion with streaming token telemetry (`prompt_tokens`, `completion_tokens`) for FinOps governance.
3. `$0` infrastructure/API cost for local development, CI benchmarking, and portfolio evaluation, without vendor lock-in to a single hosted LLM API.

## Decision

Adopt a **Hybrid `$0` AI Stack** integrated through **Spring AI `1.0.3` GA** abstractions:

1. **Local Embeddings via Windows Native Ollama (`bge-m3`, 1024-dim)**:
   - Configured in `backend/src/main/resources/application.yml` (`spring.ai.model.embedding=ollama`, `ollama.embedding.options.model=bge-m3`, `pgvector.dimensions=1024`).
   - Wrapped with `DeduplicatingEmbeddingModel` (`AiModelConfig.java`) using a Virtual-Thread-safe `ThreadLocal` turn scope and a 5-second bounded micro-cache (`256` entries) so L2 semantic-cache lookup and `PgVectorStore` similarity search never embed the same query twice.
2. **Primary & Fallback Cloud Chat via OpenAI-Compatible Adapters**:
   - **Primary:** Groq Cloud (`openai/gpt-oss-120b`) via `spring-ai-starter-model-openai` with `temperature: 0.1` and `stream-usage: true`.
   - **Fallback:** Google AI Studio Gemini (`gemini-3.5-flash`) via OpenAI-compatible endpoint (`https://generativelanguage.googleapis.com/v1beta/openai`), wired in `AiModelConfig.java` (`documind.rag.llm.fallback-enabled=true`).
   - Streaming uses `ChatClient...stream().chatResponse()` (with `CL100K_BASE` token fallback in `RagChatStreamService.java`) and a dedicated Virtual-Thread `HttpClient` connector for non-blocking SSE delivery.

## Alternatives Considered

- **Hosted Cloud Embeddings (OpenAI `text-embedding-3-large` / Cohere):** Rejected due to per-token cost during bulk re-indexing, external egress of internal document chunks during ingestion, and network latency on every query.
- **Local LLM Chat Inference (Ollama 7B/14B on CPU):** Rejected because CPU-only generation yields unacceptable time-to-first-token (`> 10s`) compared to Groq's ~`1.5s` upstream TTFB.
- **Single Cloud Chat Provider without Fallback:** Rejected because free-tier rate limits (`429`) or transient outages on a single provider would break enterprise Q&A availability.

## Consequences

- **Positive:**
  - `$0` embedding cost and zero third-party egress of raw document chunks during ingestion.
  - `DeduplicatingEmbeddingModel` eliminates duplicate embedding HTTP calls between L2 cache checks and hybrid retrieval.
  - Automatic Groq-to-Gemini failover preserves availability under free-tier throttling.
  - `LoadTestSimulatedChatModel` (`loadtest` profile) enables deterministic 120-VU k6 stress testing of real JWT, Redis, `pgvector`, FTS, and MinIO paths without exhausting cloud quotas.
- **Negative / Trade-offs:**
  - On GPU-less hosts (verified on `Intel Iris Xe` with `size_vram=0`), Ollama `bge-m3` (`566.7M` F16) is CPU-bound at `~4.1 embeds/sec` (`236–255ms/embed`), causing `uncached_ttft_ms p95 = 16.72s` during 80-embedding `t=0` bursts (`load-tests/LOAD_TEST_REPORT.md`). Production deployments targeting `< 2.5s` uncached TTFT under high concurrency require GPU-accelerated embedding nodes.

## Code Anchors

- `backend/src/main/java/com/documind/infrastructure/ai/AiModelConfig.java`
- `backend/src/main/java/com/documind/infrastructure/ai/DeduplicatingEmbeddingModel.java`
- `backend/src/main/java/com/documind/infrastructure/ai/LoadTestSimulatedChatModel.java`
- `backend/src/main/java/com/documind/service/rag/RagChatStreamService.java`
- `backend/src/main/resources/application.yml`
