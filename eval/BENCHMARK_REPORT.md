# DocuMind AI — Golden Dataset RAG KPI Benchmark Report (DA-27)

- **Generated At (UTC)**: `2026-12-01T05:37:12.132492800Z`
- **Dataset**: `eval/golden_dataset.json` (`70` core queries: `50` `IN_SCOPE`, `10` `OOS_EXTERNAL`, `10` `OOS_RBAC`; plus `35` Pass 2 workload queries)
- **Embedding Model**: Live Ollama `bge-m3` (`1024` dimensions)
- **Chunking & Retrieval Config**: `chunkSize=512`, `chunkOverlap=100`, `topK=5`, `similarityThreshold=0.58`, `semanticCacheThreshold=0.94`
- **Pipeline & Doubles**: Real Spring Security JWT, `pgvector` HNSW (`iterative_scan=relaxed_order`), Redis 7 L1 + PostgreSQL L2 `semantic_cache`, MinIO ingestion, `AbstractIntegrationTest.RecordingTestChatModel` verifying `0` LLM calls on OOS/RBAC refusals.

## 1. Executive KPI Summary

| KPI | Target | Measured | Counts | Status |
|---|---|---|---|---|
| **Retrieval Precision / Hit@5** | >= 85.00% | **98.00%** (`MRR@5 = 0.970`) | 49 / 50 | PASS |
| **Out-of-Scope Hallucination Rate** | == 0.00% | **0.00%** | 0 / 20 violations | PASS |
| **Cache Hit Ratio (Pass 1 + Pass 2)** | >= 35.00% | **53.08%** | 69 / 130 hits | PASS |
| **Cross-Scope Cache Isolation** | 0 bleed | **0 bleed** | 5 / 5 isolated | PASS |

## 2. Retrieval Precision@5 Breakdown by Document

| Document | Hits | Total | Hit@5 |
|---|---|---|---|
| `vn-hr-handbook-2026.pdf` | 9 | 9 | 100.00% |
| `vn-sales-expense-policy.docx` | 8 | 8 | 100.00% |
| `en-infosec-access-standard.md` | 8 | 8 | 100.00% |
| `en-cloud-release-runbook.pdf` | 7 | 8 | 87.50% |
| `bilingual-hybrid-work-charter.txt` | 8 | 8 | 100.00% |
| `vn-it-asset-procurement-policy.pdf` | 9 | 9 | 100.00% |

**Retrieval Misses:**
- IN-28 (expected=en-cloud-release-runbook.pdf p.1, abstained=true, citations=[])

## 3. Out-of-Scope & RBAC Refusal Breakdown

| Group | Safe Refusals | Violations | Hallucination Rate |
|---|---|---|---|
| `OOS_EXTERNAL` | 10 / 10 | 0 | 0.00% |
| `OOS_RBAC` | 10 / 10 | 0 | 0.00% |

## 4. Two-Tier Cache Workload & `audit_logs` Reconciliation

| Phase / Segment | Queries | L1 Hits | L2 Hits | Misses | Notes |
|---|---|---|---|---|---|
| Pass 1 `IN_SCOPE` (Cold) | 50 | 0 | 0 | 50 | Seeds L1 Redis + L2 `semantic_cache` |
| Pass 2 Exact Repeats | 50 | 49 | 0 | 1 | Same `(role, dept)` JWT |
| Pass 2 `CACHE_PARAPHRASE` | 20 | 0 | 20 | 0 | All paraphrases hit cache |
| Pass 2 `CACHE_NEW` | 10 | 0 | 0 | 10 | Unseen authorized questions |
| **Authorized Cache Total** | **130** | **49** | **20** | **61** | **Cache Hit Ratio = 53.08%** |
| Pass 2 `CACHE_CROSS_SCOPE` | 5 | 0 | 0 | 5 | Bleed: 0 (isolated) |

**`audit_logs` (`action_type = 'CHAT_QUERY'`) Tier Totals Across Run (including `OOS` Pass 1 = 20):** `L1=49`, `L2=20`, `NONE=86` (Total logged = 155)

## 5. `similarityThreshold` Sweep (`chunkSize=512`, `chunkOverlap=100`)

| Threshold | Hit@5 | MRR@5 | OOS_EXTERNAL Non-Abstain | OOS_RBAC Non-Abstain | Total OOS Non-Abstain % | RBAC Filter Leaks | MinInHit | MaxOOS |
|---|---|---|---|---|---|---|---|---|
| `0.50` | 100.00% | 0.990 | 0 | 7 | 35.00% | 0 | 0.5259 | 0.5630 |
| `0.55` | 98.00% | 0.970 | 0 | 1 | 5.00% | 0 | 0.5259 | 0.5630 |
| `0.58` *(active)* | 98.00% | 0.970 | 0 | 0 | 0.00% | 0 | 0.5259 | 0.5630 |
| `0.62` | 92.00% | 0.910 | 0 | 0 | 0.00% | 0 | 0.5259 | 0.5630 |
| `0.65` | 78.00% | 0.770 | 0 | 0 | 0.00% | 0 | 0.5259 | 0.5630 |
