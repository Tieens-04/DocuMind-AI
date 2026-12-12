# DocuMind AI — Release `v1.0.0`

**Enterprise Intelligent Document & Knowledge Base Assistant** — A production-hardened, multi-tenant RBAC RAG platform built with **Java 21 (Virtual Threads)**, **Spring Boot 3.4.5**, **Spring AI 1.0.3 GA**, **PostgreSQL 16 (`pgvector` + FTS)**, **Redis 7**, **MinIO**, and **Next.js App Router**.

DocuMind AI enables enterprise teams to upload internal policy documents (`.pdf`, `.docx`, `.txt`, `.md`), query them in Vietnamese or English via typed Server-Sent Events (SSE), inspect verifiable source citations with inline page-anchored previews, and govern token spend via FinOps analytics — all on a **`$0` Hybrid AI stack** with strict **zero cross-department leakage** and **0% out-of-scope hallucination**.

---

## Table of Contents

- [Product Walkthrough](#product-walkthrough)
- [Milestone 4 Acceptance Matrix (5/6 PASS + 1 Waived)](#milestone-4-acceptance-matrix-56-pass--1-waived)
- [System Architecture](#system-architecture)
- [Hybrid RAG, RBAC & Two-Tier Cache Flow](#hybrid-rag-rbac--two-tier-cache-flow)
- [Core Security & RAG Invariants](#core-security--rag-invariants)
- [Verified Benchmarks (Days 22–25)](#verified-benchmarks-days-2225)
- [Architecture Decision Records (ADRs)](#architecture-decision-records-adrs)
- [Quickstart — One-Command Demo Startup](#quickstart--one-command-demo-startup)
- [Interactive Swagger UI (OpenAPI 3)](#interactive-swagger-ui-openapi-3)
- [Testing, CI & Quality Gates](#testing-ci--quality-gates)

---

## Product Walkthrough

Screenshots below were captured directly against the live Docker Compose v1.0.0 stack via Playwright (`--headed`, `1440x900`) seeded with the 6-document bilingual Golden Corpus (`seed-demo/manifest.json`).

### 1. Enterprise Authentication & Role Entry (`/login`)
![DocuMind AI Enterprise Login](docs/screenshots/01-login-demo-accounts.png)

### 2. Typed SSE Streaming Chat, Citations & Page-Anchored PDF Preview (`/chat`)
![SSE Chat with Grounded Citation Drawer and PDF Preview](docs/screenshots/02-chat-sse-citation-pdf-preview.png)

### 3. RBAC-Scoped Document Vault & Async Ingestion Status (`/documents`)
![Documents RBAC Vault with 6 Golden Corpus Files](docs/screenshots/03-documents-rbac-vault.png)

### 4. Admin FinOps Analytics & Immutable Audit Trail (`/admin/analytics`)
![Admin FinOps Dashboard and Audit Log](docs/screenshots/04-admin-finops-dashboard.png)

---

## Milestone 4 Acceptance Matrix (5/6 PASS + 1 Waived)

| # | Requirement / Gate | Target | Verified Result (v1.0.0) | Verdict | Evidence Source |
|---|---|---|---|---|---|
| **1** | **Retrieval Precision@5 (`Hit@5`)** | `>= 85%` | **`100.00%`** (`50 / 50` Golden, `MRR@5 = 0.990`; `7 / 7` Exact-Code) | **PASS** | [`eval/BENCHMARK_REPORT.md`](eval/BENCHMARK_REPORT.md) |
| **2** | **Repeated-Query Cache Hit Ratio** | `>= 30%–40%` | **`53.85%`** (`70 / 130`: `50` L1 + `20` L2, `0` cross-scope bleed) | **PASS** | [`eval/BENCHMARK_REPORT.md`](eval/BENCHMARK_REPORT.md) |
| **3** | **Out-of-Scope Hallucination Rate** | `= 0%` | **`0.00%`** (`0 / 20` OOS & cross-dept RBAC violations; `0` LLM calls) | **PASS** | [`eval/BENCHMARK_REPORT.md`](eval/BENCHMARK_REPORT.md) |
| **4** | **Backend Test Coverage (JaCoCo)** | `>= 75%` | **`92.68%`** Instruction · **`92.51%`** Line · **`76.46%`** Branch (`13/13` packages `>= 75%`) | **PASS** | `.\mvnw.cmd verify` (`backend/pom.xml`) |
| **5** | **Response Latency (Cached / Uncached)** | Cached `< 100ms` / Uncached `< 2.5s` | Cached L1 TTFT `p95` = **`88.05ms`** (`40` VUs, PASS); cached end-to-end `p95` = `179.63ms`; uncached `p95` = `16.72s` (`120` VUs, CPU-only `bge-m3`) & live Groq `p95` = `2.70s` (`4` VUs) | **WAIVED** (`DA-29` Human SLA Waiver) | [`load-tests/LOAD_TEST_REPORT.md`](load-tests/LOAD_TEST_REPORT.md) |
| **6** | **High-Concurrency Resilience** | `>= 100` chats + `>= 20` uploads | **`120` simultaneous VUs** (`100` chats + `20` uploads): **`0.00%` `5xx`**, **`100.00%` (`440/440`) checks**, `20/20` ingested | **PASS** | [`load-tests/LOAD_TEST_REPORT.md`](load-tests/LOAD_TEST_REPORT.md) |

---

## System Architecture

```mermaid
flowchart TD
    UI["Next.js 14 App Router (Port 3002)"] -->|"HTTPS / REST + Typed SSE"| API["Spring Boot 3.4.5 API (Java 21 Virtual Threads, Port 8081)"]
    API -->|"Stateless JWT + Redis JTI Blacklist + Bucket4j CAS"| REDIS["Redis 7 (L1 Exact Cache & Rate Limit, Port 6380)"]
    API -->|"Streaming Upload (<=50MB) & Gated Inline Content"| MINIO["MinIO Private Object Storage (Ports 9000/9001)"]
    API -->|"JPA + JDBC Hybrid Search (pgvector HNSW + GIN FTS) + L2 Cache"| PG["PostgreSQL 16 + pgvector (1024-dim, Port 5432)"]
    API -->|"Local Embeddings (bge-m3, 1024-dim)"| OLLAMA["Windows Native Ollama (Port 11434)"]
    API -->|"Primary Grounded Streaming LLM"| GROQ["Groq Cloud (openai/gpt-oss-120b)"]
    API -->|"Automatic Failover LLM"| GEMINI["Google AI Studio (gemini-3.5-flash)"]
```

### Tech Stack

| Layer | Technology | Purpose |
|---|---|---|
| **Backend** | Java 21 (LTS), Spring Boot `3.4.5`, Spring AI `1.0.3` GA | Virtual Threads (`documind-sse-vt-`, `documind-audit-vt-`), clean layered architecture, `record` DTOs |
| **Security & Governance** | Spring Security 6, JJWT `0.12.6`, Bucket4j `8.14.0`, RFC 7807 `ProblemDetail` | Stateless JWT + single-use refresh rotation, `0s` Redis JTI revocation, fail-closed `prod` validator |
| **Vector & Full-Text DB** | PostgreSQL 16 + `pgvector` (HNSW) + `tsvector` GIN (`V9`) + Flyway | `1024`-dim cosine similarity (`hnsw.iterative_scan = 'relaxed_order'`), FTS RRF (`k=60`), L2 `semantic_cache` |
| **Cache & Object Storage** | Redis 7 (`noeviction`) + MinIO (`mc anonymous set none`) | RBAC-scoped L1 exact cache (`30m`), Bucket4j rate limits, streaming S3 uploads (`<=50MB`), HTTP `Range` (`206`) |
| **AI Providers (`$0` Hybrid)** | Ollama `bge-m3` (local) + Groq `openai/gpt-oss-120b` + Gemini `gemini-3.5-flash` | `DeduplicatingEmbeddingModel`, `streamUsage: true` + `CL100K_BASE` fallback, Groq-to-Gemini failover |
| **Frontend** | Next.js `14.2`, TypeScript, Tailwind CSS, Recharts, `react-markdown` | RAM-only access token, `navigator.locks` single-flight refresh, typed SSE client, citation drawer, FinOps dashboard |

---

## Hybrid RAG, RBAC & Two-Tier Cache Flow

```mermaid
sequenceDiagram
    actor User
    participant API as "ChatController / RagChatStreamService"
    participant Sec as "SecurityContext + Bucket4j + RagCacheService"
    participant PG as "PostgreSQL (pgvector + FTS)"
    participant LLM as "Groq / Gemini LLM"

    User->>API: "POST /api/v1/chat/stream (JWT + question)"
    API->>Sec: "Resolve caller RBAC scope & verify Bucket4j quota"
    Sec->>PG: "Fetch authoritative departments.cache_version"
    Sec->>Sec: "Check Redis L1 (keyed by scope + version)"
    alt "L1 Exact Cache Hit"
        Sec-->>User: "Replay SSE (citations -> tokens -> done, 0 LLM tokens)"
    else "L1 Miss"
        Sec->>PG: "Query L2 semantic_cache (cosine >= 0.94, bypass if STRUCTURED/CLAUSE)"
        alt "L2 Semantic Hit + Live ACL Check"
            Sec-->>User: "Promote to L1 & replay SSE (0 LLM tokens)"
        else "Cache Miss"
            API->>PG: "Hybrid Retrieval: pgvector HNSW (ef_search=40) + FTS RRF (k=60) + RBAC Filter"
            alt "0 Chunks Pass Threshold (0.58)"
                API-->>User: "Deterministic Safe Refusal (0 Answer LLM tokens)"
            else "Chunks Verified by Java Defense-in-Depth"
                API-->>User: "SSE event: citations (signed /content?token=...)"
                API->>LLM: "Stream grounded prompt (<context> tags)"
                LLM-->>API: "Incremental tokens + Usage"
                API-->>User: "SSE event: token* -> event: done (persist session + audit_logs)"
            end
        end
    end
```

---

## Core Security & RAG Invariants

1. **Dual-Layer Vector RBAC (Zero Cross-Department Leakage):**
   Every chunk stored in `pgvector` carries non-null metadata (`document_id`, `file_name`, `department_id`, `access_level`, `doc_version`, `chunk_index`, plus `page_number >= 1` for PDFs; null keys are omitted per `V7`). Every retrieval attaches a server-enforced `Filter.Expression` derived strictly from `SecurityContextHolder` via `RbacVectorFilterFactory`, followed by Java Defense-in-Depth re-verification against live `DocumentEntity` state in `VectorRetrievalService` and `GroundedSystemPromptService`:
   - `STANDARD_EMPLOYEE`: `PUBLIC` + own-department `DEPARTMENT` (never `CONFIDENTIAL`).
   - `DEPARTMENT_MANAGER`: `PUBLIC` + all access levels (`DEPARTMENT`, `CONFIDENTIAL`) within own department; document CRUD restricted to own department.
   - `SYSTEM_ADMIN`: Global governance, cross-department administration, and `/api/v1/admin/**` FinOps analytics.
2. **Deterministic Anti-Hallucination Refusal:**
   When zero chunks pass `similarityThreshold` (`0.58`) or Triple-Gate hybrid admission, the backend short-circuits in Java and immediately returns `"Không tìm thấy thông tin trong tài liệu nội bộ"` with `abstained: true` and `0` Answer LLM tokens.
3. **Download-Gated Inline Document Previews:**
   `MinioBucketPolicyEnforcer` clears any public bucket policy at startup. Citation links point to `GET /api/v1/documents/{id}/content?token=...` signed with domain-separated HMAC-SHA256 tokens (`DocumentPreviewTokenService`) that re-verify JWT session revocation and live document ACLs at download time.
4. **Post-RBAC Rate Limiting & Fail-Closed Production Posture:**
   Bucket4j + Lettuce Redis enforce per-role quotas (`15/30/60` chat/min, `5/10` upload/min, `10/60` login/min, `60/ip` refresh/min) serialized via `1024`-stripe bounded `tryLock`. `ProdSecurityStartupValidator` fails startup if `prod` uses default secrets, `dev` fallback (`dev-caller-fallback.enabled: false`), or insecure CORS; `application-prod.yml` disables Flyway `db/seed` and Swagger UI (`/v3/api-docs`, `/swagger-ui/**` return `401`).

---

## Verified Benchmarks (Days 22–25)

All numbers below come directly from executed CI/Testcontainers suites, `eval/BENCHMARK_REPORT.md`, and `load-tests/LOAD_TEST_REPORT.md`.

### Day 22 — Dual JaCoCo Coverage Gate (`DA-26`)

Executed via `.\mvnw.cmd verify` against real Testcontainers (`pgvector/pgvector:pg16`, `redis:7-alpine`, `minio`):

| Metric / Scope | Target | Measured | Status |
|---|---|---|---|
| **Test Suite** | All pass (`0` failures) | `563` tests run (`0` failures, `0` errors, `12` smoke-gated) | **PASS** |
| **Bundle Instruction Coverage** | `>= 75.00%` | **`92.68%`** (`38,087 / 41,096`) | **PASS** |
| **Bundle Line Coverage** | `>= 75.00%` | **`92.51%`** (`9,445 / 10,210`) | **PASS** |
| **Bundle Branch Coverage** | `>= 75.00%` | **`76.46%`** (`3,868 / 5,059`) | **PASS** |
| **13 Core Backend Packages** | `>= 75.00%` Line & Branch each | `13 / 13` packages `>= 89.62%` Line & `>= 75.27%` Branch | **PASS** |

### Days 23–24 — Golden Dataset KPI & Hybrid RRF Evaluation (`DA-27` / `DA-28`)

Evaluated on `eval/golden_dataset.json` (`70` core queries: `50 IN_SCOPE`, `10 OOS_EXTERNAL`, `10 OOS_RBAC`; plus `35` Pass 2 cache queries) with live Ollama `bge-m3` (`1024`-dim, `chunkSize=512`, `chunkOverlap=100`, `topK=5`, `similarityThreshold=0.58`, `semanticCacheThreshold=0.94`):

| Benchmark / KPI | Target | Vector-Only (`hybrid=false`) | Hybrid RRF (`k=60`, Triple-Gate) | Status |
|---|---|---|---|---|
| **Golden Dataset `Hit@5` (`50 IN_SCOPE`)** | `>= 85.00%` | `98.00%` (`49 / 50`, `MRR@5 = 0.970`) | **`100.00%`** (`50 / 50`, `MRR@5 = 0.990`) | **PASS** |
| **Exact-Code & Clause Suite (`7 IN + 7 OOS`)** | `100%` | `71.43%` (`5 / 7`, missed `SOP-IT-2026`, `QĐ-HR-2026/08`) | **`100.00%`** (`7 / 7`, `MRR@5 = 1.000`) | **PASS** |
| **Out-of-Scope & RBAC Hallucination Rate** | `== 0.00%` | `0.00%` (`0 / 20` violations) | **`0.00%`** (`0 / 20` violations) | **PASS** |
| **Two-Tier Cache Hit Ratio (`130` Auth Queries)** | `>= 35.00%` | — | **`53.85%`** (`70 / 130`: `50` L1 + `20` L2) | **PASS** |
| **Cross-Scope Cache Isolation (`5` Probes)** | `0` bleed | — | **`0` bleed** (`5 / 5` isolated) | **PASS** |

### Day 25 — k6 Load Testing & Concurrency Tuning (`DA-29`)

Mixed `120`-VU burst (`40` cached chats across `40` `SALES` users + `60` uncached chats across `20` `IT` users + `20` concurrent `.txt` uploads) on `SPRING_PROFILES_ACTIVE=dev,loadtest`, plus isolated `40`-VU cached verification and `4`-VU live Groq TTFT check:

| Scenario / Metric | SLA Target | Before Tuning | After Tuning (`1024`-Stripe Lock + HikariCP) | Status / Notes |
|---|---|---|---|---|
| **Mixed 120-VU `five_xx_rate`** | `0%` | `69.16%` (`83 / 120` Bucket4j CAS `503`) | **`0.00%`** (`0 / 120`) | **PASS** |
| **Mixed 120-VU `http_req_failed`** | `0%` | `61.48%` (`83 / 135`) | **`0.00%`** (`0 / 209`) | **PASS** |
| **Mixed 120-VU Functional Checks** | `100%` | `24.31%` (`107 / 440`) | **`100.00%`** (`440 / 440`, `20/20` uploads ingested) | **PASS** |
| **Isolated 40-VU `cached_ttft_ms` (`p95`)** | `< 100ms` | `1.52s` (mixed single-user lock contention) | **`88.05ms`** (`min=16ms`, `med=64.5ms`, `max=91ms`) | **PASS** |
| **Isolated 40-VU `cached_duration_ms` (`p95`)** | `< 100ms` | `6.78s` | `179.63ms` (`min=95.27ms`, `med=135.28ms`) | **WAIVED (`DA-29`)** — DB ACL/audit verification overhead |
| **Mixed 120-VU `uncached_ttft_ms` (`p95`)** | `< 2500ms` | `7.31s` (`46` failed `503`) | `16.72s` (`min=1.55s`, `med=9.19s`) | **WAIVED (`DA-29`)** — CPU-only `bge-m3` bottleneck (see below) |
| **Live Groq 4-VU `live_ttft_ms` (`p95`)** | `< 2500ms` | — | `2.70s` (`min=2.41s`, `med=2.53s`) | **WAIVED (`DA-29`)** — CPU `bge-m3` + ~`1.5s` Groq TTFB |

> [!NOTE]
> **Transparent Hardware Disclosure (`bge-m3` CPU-Only Ceiling):** Benchmarks were executed on a Windows laptop with `Intel(R) Iris(R) Xe Graphics` (no CUDA VRAM), so local Ollama `bge-m3:latest` (`566.7M` F16) ran **CPU-only (`size_vram=0`)** at `236–255ms` per sequential embedding (`~4.1 embeds/sec`). Firing `60` uncached chats + `20` uploads simultaneously at `t=0` queues `80` embeddings for `~16–19s`. Production deployments targeting `< 2.5s` uncached TTFT under high concurrency require GPU-accelerated embedding inference or horizontally scaled embedding replicas.

---

## Architecture Decision Records (ADRs)

Full design rationales, rejected alternatives, and source-code anchors live in [`docs/adr/README.md`](docs/adr/README.md):

- [ADR-0001](docs/adr/0001-hybrid-zero-cost-ai-stack.md) — Hybrid `$0` AI Stack (`bge-m3` Local + Groq Primary + Gemini Fallback)
- [ADR-0002](docs/adr/0002-minio-streaming-and-gated-inline-preview.md) — Streaming MinIO Ingestion & Download-Gated Inline Preview
- [ADR-0003](docs/adr/0003-two-tier-rbac-scoped-rag-cache.md) — Two-Tier RBAC-Scoped RAG Cache & Monotonic DB-Backed Invalidation
- [ADR-0004](docs/adr/0004-hybrid-fts-pgvector-rrf-retrieval.md) — Hybrid PostgreSQL FTS + `pgvector` HNSW Retrieval via RRF (`k=60`)
- [ADR-0005](docs/adr/0005-dual-layer-vector-rbac-and-deterministic-refusal.md) — Dual-Layer Vector RBAC Filtering & Deterministic Zero-Hallucination Refusal

---

## Quickstart — One-Command Demo Startup

### 1. Canonical Host Port Allocation (FlintFlow-Safe)

All host ports are parameterized in `.env.example` so DocuMind AI runs cleanly alongside other local stacks without port conflicts:

| Service | Host Port | Container Port | Notes |
|---|---|---|---|
| **PostgreSQL 16 + `pgvector`** | `5432` | `5432` | `POSTGRES_PORT`, `1024`-dim HNSW + GIN FTS |
| **Redis 7 (Alpine)** | `6380` | `6379` | `REDIS_PORT`, L1 Cache + JTI Blacklist + Bucket4j |
| **MinIO S3 API / Console** | `9000` / `9001` | `9000` / `9001` | `MINIO_API_PORT` / `MINIO_CONSOLE_PORT`, private bucket `documind-documents` |
| **Spring Boot Backend** | `8081` | `8080` | `SERVER_PORT`, OpenAPI + REST + Typed SSE |
| **Next.js Frontend** | `3002` | `3000` | `FRONTEND_PORT` |
| **Ollama (Host Native)** | `11434` | — | `OLLAMA_BASE_URL` (`host.docker.internal:11434` from Docker) |

### 2. Prerequisites & Zero-State One-Command Demo

- **Docker Desktop** (running) + **Node.js 20+** + **Ollama** installed natively on the host
- **Groq API Key** (`GROQ_API_KEY`) and optional **Gemini fallback API Key** (`GEMINI_API_KEY`)

```powershell
# 1. Pull the multilingual 1024-dim embedding model once (and ensure Ollama is serving)
ollama pull bge-m3

# 2. Create .env from .env.example only if missing, then set GROQ_API_KEY
#    (start-demo also copies .env.example automatically when .env does not exist)
if (-not (Test-Path .env)) { Copy-Item .env.example .env }

# 3. One-command zero-state startup:
#    resets only the documind-ai stack (-Clean), builds containers, waits for healthchecks,
#    uploads the 6 Golden Corpus files (seed-demo/corpus/*) idempotently, and warms 5 SSE chat turns
.\scripts\start-demo.ps1 -Clean
```

```bash
# Linux / macOS equivalent (does not overwrite existing .env or require +x bit)
[ -f .env ] || cp .env.example .env
sh scripts/start-demo.sh --clean
```

Useful standalone demo commands:

```powershell
# Re-run idempotent corpus seeding without chat warmup (skips already-COMPLETED documents)
node scripts/seed-demo.mjs --skip-chat

# Regenerate the 4 headed Playwright screenshots (1440x900) into docs/screenshots/
node scripts/capture-screenshots.mjs
```

### 3. Development Seed Accounts (`V3`, `dev` profile only)

When `SPRING_PROFILES_ACTIVE=dev` (default in `.env.example`), Flyway seeds three test accounts via `V3__seed_dev_data.sql` (strictly excluded in `prod` via `application-prod.yml`), paired with the 6-document bilingual corpus in `seed-demo/manifest.json`:

| Role | Department | Email | Password |
|---|---|---|---|
| `SYSTEM_ADMIN` | `IT` | `admin@documind.ai` | `DocuMind@2026!` |
| `DEPARTMENT_MANAGER` | `HR` | `manager.hr@documind.ai` | `DocuMind@2026!` |
| `STANDARD_EMPLOYEE` | `SALES` | `employee.sales@documind.ai` | `DocuMind@2026!` |

---

## Interactive Swagger UI (OpenAPI 3)

In non-production profiles (`dev`), SpringDoc OpenAPI 3 exposes full interactive specs (`35` HTTP operations across `24` paths, RFC 7807 `ProblemDetail` schemas, and `text/event-stream` Typed SSE multi-frame examples):

- **Swagger UI:** `http://localhost:8081/swagger-ui.html`
- **OpenAPI JSON:** `http://localhost:8081/v3/api-docs`

### 1-Click Try-it-out Flow
1. Open `http://localhost:8081/swagger-ui.html`.
2. Expand **`Authentication` → `POST /api/v1/auth/login`**, click **Try it out**, and execute the pre-filled dev payload (`manager.hr@documind.ai` / `DocuMind@2026!`).
3. Copy `accessToken` from the `200 OK` response, click **Authorize** at the top-right, paste the token into `bearerAuth`, and authorize (`persistAuthorization` preserves your token across page reloads).
4. Test any endpoint directly (`POST /api/v1/documents/upload`, `POST /api/v1/chat/stream`, or login as `admin@documind.ai` for `/api/v1/admin/**`).

> [!IMPORTANT]
> In `prod` (`SPRING_PROFILES_ACTIVE=prod`), `application-prod.yml` disables both `springdoc.api-docs` and `springdoc.swagger-ui`, and `SecurityConfig` denies unauthenticated access to `/v3/api-docs/**` and `/swagger-ui/**` (`401`).

---

## Testing, CI & Quality Gates

Global `mvn` is not required on Windows; always use the committed Maven Wrapper (`.\mvnw.cmd` in PowerShell, `./mvnw` in Linux/CI):

```powershell
# Backend full verification (Unit + Testcontainers pgvector/redis/minio + JaCoCo >= 75% + Package)
cd backend
.\mvnw.cmd verify

# Golden Dataset RAG KPI evaluation (requires running Ollama bge-m3)
.\mvnw.cmd test -Dtest=GoldenDatasetKpiBenchmarkTest -Dsmoke=true

# Frontend checks (Lint + Typecheck + Vitest + Production Build)
cd ..\frontend
npm run lint
npm run typecheck
npm run test
npm run test:e2e   # Always runs Playwright in --headed mode

# k6 load tests (requires Docker stack on SPRING_PROFILES_ACTIVE=dev,loadtest)
cd ..\load-tests
.\run-k6.ps1
```

### CI Pipeline (`.github/workflows/ci.yml`)

Every push to `main` and pull request runs three parallel jobs:
1. **`security-hygiene`**: Gitleaks full-history secret scan + repository baseline checks (`dev-caller-fallback.enabled: false`, `include-stacktrace: never`, `NEXT_PUBLIC_DEMO_ACCOUNTS=false`, `mc anonymous set none`, `127.0.0.1` host bindings).
2. **`backend-verify`**: Java 21 `./mvnw -B verify` with Testcontainers and JaCoCo `>= 75%` bundle & 13-package enforcement.
3. **`frontend-verify`**: Node 20 `npm ci`, `node --test scripts/demo-scripts.test.mjs`, ESLint, `tsc --noEmit`, Vitest suite, and fail-closed production Next.js build.
