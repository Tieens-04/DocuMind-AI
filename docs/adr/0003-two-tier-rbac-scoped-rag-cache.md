# ADR-0003: Two-Tier RBAC-Scoped RAG Cache & Monotonic DB-Backed Invalidation

- **Status:** Accepted
- **Date:** 2026-12-03
- **Deciders:** DocuMind AI Engineering

## Context

Repeated and paraphrased enterprise questions incur redundant `bge-m3` embedding latency and Groq/Gemini LLM calls. However, naive question-keyed or global semantic caching introduces a critical **RBAC cache-poisoning vulnerability** (`CONFIDENTIAL` answers leaking to `STANDARD_EMPLOYEE`, or stale chunks served after a document is updated, reclassified, or deleted).

## Decision

Implement a **two-tier RBAC-scoped cache** coordinated by `RagCacheService.java` with **authoritative PostgreSQL version pinning**:

1. **Tier 1 (L1) — Redis Exact Cache (`30m` TTL, `32KB`/entry cap, `2000` max index entries):**
   - Keys (`documind:rag:l1:v1:` and `documind:rag:l1:ctx:v1:` for multi-turn rewritten queries) embed `(scope.cacheScopeKey(), authoritativeDbVersion)` where `cacheScopeKey` encodes role and department scope (`EMPLOYEE:DEPT:<deptId>`, `MANAGER:DEPT:<deptId>`, `ADMIN:GLOBAL`, `ADMIN:DEPT:<deptId>`).
   - Serves synchronous SSE replay (`< 50ms` Redis lookup, `88.05ms p95` isolated `40`-VU cached TTFT) with `0` LLM tokens.
2. **Tier 2 (L2) — PostgreSQL `pgvector` Semantic Cache (`24h` TTL, cosine `>= 0.94`):**
   - `SemanticCacheVectorRepository` queries `semantic_cache` filtered by `scope_key`, `version_epoch`, and cosine similarity `>= 0.94` (`SET LOCAL hnsw.iterative_scan = 'relaxed_order'`), promoting hits back into Redis L1.
   - Queries containing `STRUCTURED` or `CLAUSE` exact identifiers (`HybridQueryParser`) bypass L2 semantic cache so `SOP-IT-2026` never matches `SOP-HR-2026` by high embedding similarity.
3. **Zero-Stale Invalidation & Live Citation Re-Verification:**
   - Every lookup reads the authoritative `cache_version` from PostgreSQL (`departments.cache_version` / `SUM(cache_version)` for `ADMIN:GLOBAL`) — never trusting Redis `documind:rag:ver:*` as authoritative — and reconciles L1 reads via atomic Redis `MGET` to prevent TOCTOU races.
   - Post-commit mutations (`upload`, `replace`, `patch`, `delete`, department deletion) execute a single atomic Lua script (`MONOTONIC_MULTI_VERSION_SET_SCRIPT`) carrying `retiredVersion + 1` on empty department deletion so `ADMIN:GLOBAL` never regresses.
   - Every cached citation is re-verified live against `DocumentEntity` status, `currentVersion`, and caller ACL, and re-signed with a fresh `DocumentPreviewTokenService` URL before delivery.

## Alternatives Considered

- **Global Question-Hash Redis Cache:** Rejected due to cross-department and cross-role data leakage.
- **Using Redis `documind:rag:ver:*` as the Primary Version Authority:** Rejected because Redis is an asynchronous post-TX mirror that can lag behind PostgreSQL transactions or lose state on restart, risking stale reads after document reclassification.
- **Full Cache Flush (`FLUSHDB` / `SCAN + DEL`) on Document Mutation:** Rejected because it evicts unrelated departments' caches and causes Redis latency spikes under load.

## Consequences

- **Positive:**
  - Verified **`53.85%` Cache Hit Ratio** (`70/130`: `50` L1 + `20` L2) and **`0` cross-scope bleed (`5/5`)** in `eval/BENCHMARK_REPORT.md`.
  - Isolated multi-user cached TTFT measured at **`88.05ms p95`** (`load-tests/LOAD_TEST_REPORT.md`).
  - Zero-token replay for exact and paraphrased queries without sacrificing ACL freshness.
- **Negative / Trade-offs:**
  - Each cache lookup performs a fast PostgreSQL version check and live citation ACL verification, keeping end-to-end HTTP `cached_duration_ms` around `179.63ms p95` isolated (`> 100ms` pure Redis latency) as a deliberate security-over-speed trade-off.

## Code Anchors

- `backend/src/main/java/com/documind/service/rag/RagCacheService.java`
- `backend/src/main/java/com/documind/infrastructure/vector/SemanticCacheVectorRepository.java`
- `backend/src/main/java/com/documind/service/rag/HybridQueryParser.java`
- `backend/src/test/java/com/documind/integration/ScopedRagCacheIntegrationTest.java`
