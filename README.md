# DocuMind AI

Enterprise RAG knowledge assistant built with **Java 21 (Virtual Threads)**, **Spring Boot 3.4.5**, **Spring AI 1.0.3**, **PostgreSQL 16 (`pgvector` + FTS)**, **Redis 7**, **MinIO**, and **Next.js 14**.

Turn internal documents (`.pdf`, `.docx`, `.txt`, `.md`) into a department-scoped AI chat workspace with typed SSE streaming, page-anchored citations, zero-hallucination refusal, and FinOps token tracking.

![SSE Chat with Citations and PDF Preview](docs/screenshots/02-chat-sse-citation-pdf-preview.png)

<details>
<summary>More UI Screenshots (Login, Document Vault, FinOps Dashboard)</summary>

- **Enterprise Login & Role Switcher:** ![Login](docs/screenshots/01-login-demo-accounts.png)
- **RBAC Document Vault:** ![Documents](docs/screenshots/03-documents-rbac-vault.png)
- **Admin FinOps & Audit Trail:** ![FinOps](docs/screenshots/04-admin-finops-dashboard.png)

</details>

---

## Key Capabilities & Architecture

```mermaid
flowchart LR
    UI["Next.js 14 UI (Port 3002)"] -->|"REST + Typed SSE"| API["Spring Boot 3.4.5 API (Port 8081)"]
    API -->|"JWT Blacklist, L1 Cache, Bucket4j"| REDIS["Redis 7 (Port 6380)"]
    API -->|"Streaming Files & Signed Previews"| MINIO["MinIO S3 (Ports 9000/9001)"]
    API -->|"pgvector HNSW + GIN FTS + L2 Cache"| PG["PostgreSQL 16 (Port 5432)"]
    API -->|"Local Embeddings (bge-m3, 1024d)"| OLLAMA["Host Ollama (Port 11434)"]
    API -->|"Primary Chat LLM"| GROQ["Groq (openai/gpt-oss-120b)"]
    API -->|"Failover Chat LLM"| GEMINI["Gemini (gemini-3.5-flash)"]
```

- **Dual-Layer Vector RBAC:** Enforces `Filter.Expression` at `pgvector`/FTS query time plus live Java ACL verification (`STANDARD_EMPLOYEE`, `DEPARTMENT_MANAGER`, `SYSTEM_ADMIN`) — zero cross-department leakage.
- **Hybrid Retrieval & Safe Refusal:** Combines `pgvector` cosine search (`topK=5`, `similarityThreshold=0.58`) with PostgreSQL FTS RRF (`k=60`); refuses with `"Không tìm thấy thông tin trong tài liệu nội bộ"` (`0` answer tokens) when no chunks qualify.
- **Two-Tier Cache & FinOps:** Redis L1 exact cache + `pgvector` L2 semantic cache (`0.94` threshold) with monotonic DB cache-version invalidation, Bucket4j rate limiting, and per-query `audit_logs`.
- **Private Storage & Gated Previews:** MinIO stays private (`mc anonymous set none`); citations issue short-lived HMAC-SHA256 `/content?token=...` preview URLs.

Deep-dive design rationales live in [`docs/adr/README.md`](docs/adr/README.md) (`ADR-0001` through `ADR-0005`).

---

## Verified Quality & Benchmarks

| Metric | Target | Measured Result | Report |
|---|---|---|---|
| **Retrieval `Hit@5` (`50` in-scope queries)** | `>= 85%` | **`100.00%`** (`MRR@5 = 0.990`) | [`eval/BENCHMARK_REPORT.md`](eval/BENCHMARK_REPORT.md) |
| **Exact-Code & Clause Retrieval (`7` queries)** | `100%` | **`100.00%`** (`MRR@5 = 1.000`) | [`eval/BENCHMARK_REPORT.md`](eval/BENCHMARK_REPORT.md) |
| **Out-of-Scope & RBAC Hallucination Rate** | `0%` | **`0.00%`** (`0 / 20` violations) | [`eval/BENCHMARK_REPORT.md`](eval/BENCHMARK_REPORT.md) |
| **Two-Tier Cache Hit Ratio (`130` queries)** | `>= 35%` | **`53.85%`** (`50` L1 + `20` L2, `0` bleed) | [`eval/BENCHMARK_REPORT.md`](eval/BENCHMARK_REPORT.md) |
| **Backend Coverage (Testcontainers + JaCoCo)** | `>= 75%` | **`93.53%`** Line · **`77.95%`** Branch (`611` executed / `624` total tests; `13` `-Dsmoke=true`) | `.\mvnw.cmd verify` |
| **120-VU Mixed Load (`100` chats + `20` uploads)** | `0%` `5xx` | **`0.00%` `5xx`**, **`100%`** (`440/440`) checks | [`load-tests/LOAD_TEST_REPORT.md`](load-tests/LOAD_TEST_REPORT.md) |
| **Cached L1 TTFT (`40` VUs, `p95`)** | `< 100ms` | **`88.05ms`** (`179.63ms` end-to-end) | [`load-tests/LOAD_TEST_REPORT.md`](load-tests/LOAD_TEST_REPORT.md) |

> **Hardware Note:** Benchmarks ran on a CPU-only laptop (`Intel Iris Xe`, `size_vram=0`) where `bge-m3` averages `~4.1 embeds/sec`, yielding `16.72s` uncached `p95` TTFT under an 80-embedding concurrent burst (`2.70s` `p95` on 4-VU live Groq). GPU-backed embedding inference is recommended for `< 2.5s` uncached TTFT under heavy concurrency.

---

## Quickstart

### Prerequisites
- **Docker Desktop** (running), **Node.js 20+**, and native **Ollama**
- **Groq API Key** (`GROQ_API_KEY`) and optional **Gemini API Key** (`GEMINI_API_KEY` fallback)

### 3-Step Local Startup

```powershell
# 1. Pull the embedding model and keep Ollama running
ollama pull bge-m3

# 2. Configure environment variables (set GROQ_API_KEY / GEMINI_API_KEY)
if (-not (Test-Path .env)) { Copy-Item .env.example .env }

# 3. Build, start Docker stack, seed 6 sample documents, and warm up chat
.\scripts\start-demo.ps1 -Clean
# Linux / macOS: sh scripts/start-demo.sh --clean
```

- **Web App:** `http://localhost:3002`
- **API & Swagger UI (`dev` profile):** `http://localhost:8081/swagger-ui.html`

> **Runtime Notes:**
> - **Keep Ollama running (`ollama serve` on port `11434`) before chatting or uploading:** `bge-m3` handles all vector embeddings locally, while `GROQ_API_KEY` / `GEMINI_API_KEY` are only used for chat generation.
> - **Query by content, not filename:** Ask about document topics (e.g., *"Quy định làm việc từ xa và VPN thế nào?"*); querying only a raw filename may fall below the similarity threshold and trigger safe refusal.

### Demo Accounts (`dev` profile)

| Role | Department | Email | Password |
|---|---|---|---|
| `SYSTEM_ADMIN` | `IT` | `admin@documind.ai` | `DocuMind@2026!` |
| `DEPARTMENT_MANAGER` | `HR` | `manager.hr@documind.ai` | `DocuMind@2026!` |
| `STANDARD_EMPLOYEE` | `SALES` | `employee.sales@documind.ai` | `DocuMind@2026!` |

---

## Testing & CI

```powershell
cd backend; .\mvnw.cmd verify                                    # Unit + Testcontainers + JaCoCo >= 75%
cd ..\frontend; npm run lint; npm run typecheck; npm run test   # ESLint + TypeScript + Vitest
```

Full CI checks (Gitleaks secret scan, config hygiene, backend verify, frontend build) are defined in [`.github/workflows/ci.yml`](.github/workflows/ci.yml).
