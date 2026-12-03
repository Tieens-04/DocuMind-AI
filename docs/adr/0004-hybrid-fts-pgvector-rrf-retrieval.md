# ADR-0004: Hybrid PostgreSQL FTS + `pgvector` HNSW Retrieval via RRF (`k=60`)

- **Status:** Accepted
- **Date:** 2026-12-03
- **Deciders:** DocuMind AI Engineering

## Context

Pure dense vector retrieval (`bge-m3` over `pgvector` HNSW) achieved `98.00%` `Hit@5` on general semantic queries in the 70-query Golden Dataset, but dropped to **`71.43%` (`5/7`)** on exact alphanumeric identifiers and regulatory clause codes (missing `CODE-01(SOP-IT-2026)` and `CODE-02(QĐ-HR-2026/08)`). At the same time, enabling unconstrained lexical FTS fallback risks admitting out-of-scope decoys (such as `"Điều 4 Bộ luật Lao động quy định gì?"`) that share generic keywords (`"Điều"`, `"quy định"`) with internal policies.

## Decision

Combine **PostgreSQL Full-Text Search (`fts_vector` GIN index, Flyway `V9`)** and **`pgvector` HNSW cosine search (`ef_search=40`, `hnsw.iterative_scan = 'relaxed_order'`)** using **Reciprocal Rank Fusion (`RRF`, `k=60`)** guarded by a **Triple-Gate Admission Policy** in `VectorRetrievalService.java`:

1. **Query Classification (`HybridQueryParser`):**
   - Extracts `STRUCTURED` multi-segment identifiers (e.g., `SOP-IT-2026`, `QĐ-HR-2026/08`), `STANDARD` codes (e.g., `ISO 27001`), and `CLAUSE` references (e.g., `Điều 4.2`), alongside stopword-filtered VN/EN content terms.
2. **SQL-Level Pre-Limit RBAC Pushdown (`DocumentChunkFtsRepository`):**
   - Pushes `department_id` and `access_level` predicates directly into the PostgreSQL `fts_vector` query *before* `LIMIT` so restricted chunks never occupy top-K slots.
3. **Triple-Gate Admission Rules:**
   - **Gate 1 (Strict Vector Hits):** Vector chunks meeting `similarityThreshold = 0.58` are always admitted.
   - **Gate 2 (Exact `STRUCTURED` Code Fast-Path):** Pure lexical FTS hits are admitted *only* when matching a `>= 3`-segment `STRUCTURED` code via `phraseto_tsquery`.
   - **Gate 3 (Dual-Signal Rescue for `CLAUSE`/`STANDARD`/Terms):** Lexical hits for clauses, standards, or content terms (`minMatchedTerms=5`, `minTermCoverage=0.65`) require a corroborating vector hit (`vectorRank > 0 && cosine >= rescueVectorThreshold (0.50)`), blocking out-of-scope keyword decoys.

## Alternatives Considered

- **Vector-Only Search with Lower `similarityThreshold` (`0.50`):** Rejected because sweeping `similarityThreshold` down to `0.50` caused `35.00%` (`7/20`) `OOS_RBAC` hallucination violations (`eval/BENCHMARK_REPORT.md` §5).
- **Separate Elasticsearch / OpenSearch Cluster:** Rejected to preserve the `$0` lean PostgreSQL + Redis + MinIO architecture without adding JVM search cluster memory overhead.

## Consequences

- **Positive:**
  - Golden Dataset `Hit@5` improved from `98.00%` (`MRR@5 = 0.970`) to **`100.00%` (`50/50`, `MRR@5 = 0.990`)**.
  - Exact-Code & Clause Suite `Hit@5` improved from `71.43%` (`5/7`) to **`100.00%` (`7/7`, `MRR@5 = 1.000`)**.
  - Maintained **`0.00%` (`0/20`)** Out-of-Scope & RBAC hallucination rate.
- **Negative / Trade-offs:**
  - Requires maintaining an additional `tsvector` column + GIN index on `document_chunks` (`V9`) and executing a second lightweight PostgreSQL FTS query per cache-miss retrieval.

## Code Anchors

- `backend/src/main/java/com/documind/service/rag/HybridQueryParser.java`
- `backend/src/main/java/com/documind/infrastructure/vector/DocumentChunkFtsRepository.java`
- `backend/src/main/java/com/documind/service/rag/VectorRetrievalService.java`
- `eval/BENCHMARK_REPORT.md`
