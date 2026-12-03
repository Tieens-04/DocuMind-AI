# Architecture Decision Records (ADRs)

This directory captures the core architectural decisions behind **DocuMind AI** using the **MADR** (Markdown Any Decision Records) format. Each record documents the engineering context, chosen design, rejected alternatives, operational consequences, and exact source-code anchors.

## ADR Index

| ID | Title | Status | Core Trade-off |
|---|---|---|---|
| [ADR-0001](0001-hybrid-zero-cost-ai-stack.md) | Hybrid `$0` AI Stack (`bge-m3` Local + Groq Primary + Gemini Fallback) | Accepted | Zero API cost for embeddings and cloud failover vs. CPU-bound `bge-m3` throughput on non-GPU hosts |
| [ADR-0002](0002-minio-streaming-and-gated-inline-preview.md) | Streaming MinIO Ingestion & Download-Gated Inline Preview | Accepted | Zero-heap-buffering 50MB uploads + instant download-time ACL/revocation enforcement vs. direct S3 presigned browser links |
| [ADR-0003](0003-two-tier-rbac-scoped-rag-cache.md) | Two-Tier RBAC-Scoped RAG Cache & Monotonic DB-Backed Invalidation | Accepted | `< 100ms` cached TTFT + semantic paraphrase reuse vs. extra DB version reconciliation query per request |
| [ADR-0004](0004-hybrid-fts-pgvector-rrf-retrieval.md) | Hybrid PostgreSQL FTS + `pgvector` HNSW Retrieval via RRF (`k=60`) | Accepted | `100%` recall on exact alphanumeric codes (`SOP-IT-2026`) without losing semantic search vs. maintaining dual GIN + HNSW indexes |
| [ADR-0005](0005-dual-layer-vector-rbac-and-deterministic-refusal.md) | Dual-Layer Vector RBAC Filtering & Deterministic Zero-Hallucination Refusal | Accepted | Zero cross-department leakage and `0%` out-of-scope hallucination vs. strict fail-closed dependency on Redis auth state |
