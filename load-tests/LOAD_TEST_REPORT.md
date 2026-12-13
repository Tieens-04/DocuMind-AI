# DocuMind AI — k6 Load Test & Performance Tuning Report (`DA-29`)

## 1. Test Environment & Workload Profile

- **Application Stack**: `docker-compose.yml` (`documind-backend` with `mem_limit: 1280m`, `-XX:MaxRAMPercentage=55.0`; PostgreSQL 16 `pgvector` `mem_limit: 1g`, `max_connections=100`; Redis 7 `192mb` `noeviction`; MinIO `512m`) on Docker Desktop (`12` vCPUs, `3.82 GiB` WSL2 RAM).
- **Embedding Runtime**: Native Windows Ollama `0.40.16` serving `bge-m3:latest` (`566.70M` F16, `1024`-dim) with `OLLAMA_NUM_PARALLEL=8`. Host GPU is `Intel(R) Iris(R) Xe Graphics` (no CUDA VRAM), so Ollama ran **CPU-only** (`size_vram: 0`) at `236–255ms` per single sequential `embed` (~`4.1 embeds/sec` hardware ceiling).
- **Load Generator**: `grafana/k6:latest` executed via `load-tests/run-k6.ps1`.
- **Required Env When Launching Compose for `loadtest`**: Export `SPRING_PROFILES_ACTIVE=dev,loadtest` before `docker compose up` (`application-loadtest.yml` applies `1500ms` Redis & `90s` SSE timeouts automatically while `dev`/`prod` keep `1500ms` / `120s`; export `REDIS_TIMEOUT` or `RAG_SSE_TIMEOUT` only when overriding those defaults).
- **Mixed Load Scenario (`load-tests/k6-mixed-load.js`)**: `120` simultaneous VUs on `SPRING_PROFILES_ACTIVE=dev,loadtest` (`LoadTestSimulatedChatModel` non-blocking reactive stream with `Usage`, keeping JWT -> Redis -> `bge-m3` -> `pgvector`/FTS -> MinIO -> Bucket4j CAS 100% live):
  - `40 VUs`: `cached_chats` distributed 1:1 across `40` `STANDARD_EMPLOYEE` accounts in `SALES` (`employee.sales@documind.ai` + `k6.sales.1..39@documind.ai` provisioned idempotently in `setup()` via `/api/v1/admin/users`, sharing the `EMPLOYEE:<SALES>` L1 exact-cache scope while isolating per-user Bucket4j rate-limit stripe locks).
  - `60 VUs`: `uncached_chats` distributed across `20` `STANDARD_EMPLOYEE` accounts in `IT` (`k6.it.1..20@documind.ai`, `3` VUs/user) with unique `SOP-K6-...` nonce queries bypassing L1/L2 cache and exercising real `STANDARD_EMPLOYEE` RBAC retrieval + simulated LLM stream.
  - `20 VUs`: `concurrent_uploads` (`manager.hr@documind.ai` uploading unique-byte `.txt` files scoped to `DEPARTMENT` so `SALES` L1 cache remains isolated).
  - **Seed Limitation (`V3__seed_dev_data.sql`)**: `V3__seed_dev_data.sql` remains untouched and only defines `manager.hr@documind.ai` as `DEPARTMENT_MANAGER` (there is no `IT` manager in V3 seed, so all `20` department uploads target `HR`); multi-user `SALES` and `IT` employees are provisioned dynamically in `k6` `setup()`.
- **Live Provider TTFT Scenario (`load-tests/k6-live-ttft.js`)**: `4 VUs` on `SPRING_PROFILES_ACTIVE=dev` calling live Groq/Gemini APIs within Free Tier RPM.
- **Post-Run Cache Hygiene**: After each `loadtest` run against shared Redis/PostgreSQL, `documind:rag:l1:*` in Redis and `semantic_cache` in PostgreSQL are flushed immediately so simulated responses are not served after `loadtest` is disabled. Startup fails fast (`IllegalStateException`) if `loadtest` is combined with `prod`.

---

## 2. Performance Tuning Summary (Before vs. After)

| Component / Parameter | Before | After | Purpose |
|---|---|---|---|
| `RateLimitService` Bucket4j CAS | Single `StatefulRedisConnection`, unserialized per-key CAS retries | **1024-stripe `ReentrantLock`** (`acquireKeyLock(key)` with bounded `tryLock(commandTimeout)`) around single-node CAS/reconcile | Eliminated `O(N^2)` CAS retry storms on hot keys (`1.5s` `Bucket4j TimeoutException`); expanding `64` -> `1024` stripes prevents Birthday collisions across unrelated accounts while failing closed (`503`) if Redis stalls |
| `HikariCP` (`application-loadtest.yml`) | `max=20`, `minIdle=5`, `timeout=5000ms` | `max=32`, `minIdle=8`, `timeout=10000ms` (env-parameterized) | Absorbs concurrent auth/citation/upload/turn-persistence load within Postgres `max_connections=100` |
| `pgvector` HNSW `ef_search` | Fixed implicit `40` | Parameterized `${PGVECTOR_HNSW_EF_SEARCH:40}` via `connection-init-sql` + combined `SET LOCAL` in `SemanticCacheVectorRepository` | Verified with `GoldenDatasetKpiBenchmarkTest` at `PGVECTOR_HNSW_EF_SEARCH=40` (`PASS`: `Hit@5 = 100.00% (50/50)`, `MRR@5 = 0.990`, `OOS Hallucination = 0.00%`, `Cache Hit Ratio = 53.85%`, `0` RBAC bleed) |
| Redis Lettuce Client (`RedisClientConfig`) | Default `500ms` timeout, no explicit TCP `keepAlive` | `SocketOptions.keepAlive(true)`, `TimeoutOptions.enabled()`; default `REDIS_TIMEOUT` standardized to `1500ms` across `application.yml` and `application-loadtest.yml` (overridable via env) | Prevents stale socket drops and false `503` timeouts under concurrent load without adding `commons-pool2` |
| Ingestion Concurrency (`application.yml` / `loadtest`) | `10` docs / `10` batches | `10` / `10` default preserved in `application.yml` (env-parameterized); `4` docs / `2` batches in `loadtest` | Prevents async upload batches from starving real-time chat `bge-m3` embeddings under load test |
| SSE Telemetry (`ChatStreamDoneEvent` & `RagChatStreamService`) | Only total `latencyMs` reported | Added backward-compatible `Long ttftMs` (`null` when no visible token is emitted, handles negative `System.nanoTime()`) | Enables accurate `Uncached TTFT` assertions in k6 and integration tests |

---

## 3. Mixed Load Results (`100` Chats + `20` Uploads Concurrent)

> **Verified Runtime Build**: Executed live against the final Step 4 `documind-backend` container build (`SPRING_PROFILES_ACTIVE=dev,loadtest`, `REDIS_TIMEOUT=1500ms`, `RAG_SSE_TIMEOUT=90s`, `1024`-stripe `RateLimitService` with `tryLock`, `computeTtftMs` sentinel fix, authoritative DB `RagCacheService`, survivorship-bias-free k6 metrics, and multi-user `40 SALES` / `20 IT` spread).

| Metric | SLA Target | Before Tuning | After Tuning (Step 4 Re-run) | Status / Notes |
|---|---|---|---|---|
| `five_xx_rate` (`>= 500`) | `0%` | `69.16%` (`83 / 120` HTTP `503`) | **`0.00%` (`0 / 120`)** | **PASS** — `83/83` prior errors were `Bucket4j TimeoutException` |
| `http_req_failed` | `0%` | `61.48%` (`83 / 135`) | **`0.00%` (`0 / 209`)** | **PASS** |
| Functional `checks` | `100%` | `24.31%` (`107 / 440`) | **`100.00%` (`440 / 440`)** | **PASS** — `40/40` L1 hits, `60/60` grounded misses, `20/20` uploads `202` |
| Async Ingestion Completion | `20 / 20` | `20 / 20` completed (`0.87s–10.94s`) | **`20 / 20` completed** (`15.94s–20.86s`) | **PASS** |
| `cached_duration_ms` (`p95`) | `< 100ms` | `6.78s` (`min=485.63ms`) | `min=413.8ms`, `med=1.02s`, `avg=989.19ms`, **`p95=1.19s`** (`max=1.2s`) | **FAIL** — crossed `< 100ms` under 120-VU `t=0` burst |
| `cached_ttft_ms` (`p95`) | `< 100ms` | `1.52s` (`min=321ms`) | `min=134ms`, `med=497ms`, `avg=515.15ms`, **`p95=811.49ms`** (`max=925ms`) | **FAIL** — crossed `< 100ms` under 120-VU `t=0` burst |
| `uncached_ttft_ms` (`p95`) | `< 2500ms` | `7.31s` (`14` passed; `46` failed `503`) | `min=1.55s`, `med=9.19s`, `avg=9.39s`, **`p95=16.72s`** (`max=17.57s`) | **FAIL (Human Waiver Required)** — `bge-m3` CPU-only `size_vram=0` queues 80 embeddings at `~240ms/embed` |
| `upload_status_ms` (`p95`) | `202 Accepted` | `11.71s` (`4` failed `503`) | `min=2.08s`, `med=2.39s`, `avg=2.37s`, **`p95=2.6s`** (`max=2.63s`) | **PASS (`20/20` accepted)** |

### Isolated Multi-User Cached Latency Verification (`40 VUs / 40 Users`, `-CachedOnly`)

To separate Redis L1 replay performance from the `t=0` 120-VU burst and single-user stripe lock contention:
- **40 concurrent cached VUs across 40 distinct `SALES` users** (`0` uncached, `0` uploads, `0% 5xx`, `100.00%` checks `120/120`):
  - **`cached_ttft_ms`**: `min = 16ms`, `med = 64.5ms`, `avg = 62.32ms`, `p90 = 83.4ms`, **`p95 = 88.05ms`**, `max = 91ms` — **PASS (`< 100ms`)**.
  - **`cached_duration_ms`**: `min = 95.27ms`, `med = 135.28ms`, `avg = 140.83ms`, `p90 = 177.43ms`, **`p95 = 179.63ms`**, `max = 183.82ms` — **FAIL (`> 100ms`)** (improved from `211ms` single-user by eliminating lock serialization, with remaining HTTP duration coming from synchronous user lookup, live citation verification, and turn/audit persistence around the SSE response).

---

## 4. Live Provider TTFT (`k6-live-ttft.js`, `dev` Profile, `4 VUs`)

| Metric | Target | Measured Result | Status |
|---|---|---|---|
| `five_xx_rate` | `0%` | **`0.00%` (`0 / 4`)** | **PASS** |
| `http_req_failed` | `0%` | **`0.00%` (`0 / 5`)** | **PASS** |
| Functional `checks` | `100%` | **`100.00%` (`16 / 16`)** | **PASS** |
| `live_ttft_ms` | `< 2500ms` | `min = 2.41s`, `med = 2.53s`, `avg = 2.55s`, `max = 2.71s`, **`p95 = 2.70s`** | **FAIL (Human Waiver Required)** (`2.70s > 2.50s` threshold) |
| `live_latency_ms` | — | `min = 2.51s`, `med = 2.63s`, `avg = 2.64s`, `max = 2.80s`, `p95 = 2.79s` | Measured |

The ~`2.41–2.71s` live TTFT breaks down into ~`0.24–0.96s` for 4 concurrent CPU-only `bge-m3` embeddings + `pgvector`/FTS search and ~`1.5s` upstream Groq API time-to-first-byte.

---

## 5. Golden Dataset KPI Verification (`ef_search=40`) & Bottleneck Analysis

1. **Golden Dataset RAG KPI (`PGVECTOR_HNSW_EF_SEARCH=40`, `GoldenDatasetKpiBenchmarkTest -Dsmoke=true`, `191.0s`)**:
   - **Hit@5 (Precision@5 proxy)**: **`100.00%` (`50 / 50`)**, `MRR@5 = 0.990` (Target `>= 85%` -> **PASS**)
   - **Out-of-Scope Hallucination Rate**: **`0.00%` (`0 / 20` violations)** (Target `== 0%` -> **PASS**)
   - **Cache Hit Ratio (Pass 1 + Pass 2)**: **`53.85%` (`70 / 130` hits)** (Target `>= 35%` -> **PASS**)
   - **Cross-Scope Cache Isolation**: **`0` bleed (`5 / 5` isolated)** (**PASS**)
2. **Fixed `RateLimitService` Hot-Key CAS Contention & Stripe Sizing**: Under 100+ concurrent requests for a single account, Bucket4j's `AbstractCompareAndSwapBasedProxyManager` caused `69.16%` `503` failures due to CAS retry storms exceeding `1500ms`. Serializing per-key Redis CAS/reconcile calls with bounded `tryLock(commandTimeout)` eliminated retry storms; expanding `KEY_LOCK_STRIPES` from `64` to `1024` prevented hash collisions between `60` uncached VUs and unrelated `cached_chats` VUs, and spreading `uncached_chats` across `20` `IT` accounts avoided queuing `60` calls behind one `1500ms` per-key lock (`5xx = 0.00%`). Note: single-account concurrency remains bounded by how many sequential Redis roundtrips fit within `REDIS_TIMEOUT` (`~39` calls in `1500ms`), and multi-replica deployments still contend at Redis level per hot key.
3. **Host Hardware Constraint (`bge-m3` CPU-only `size_vram=0`)**: On a laptop without CUDA GPU, `bge-m3` (`566.7M` F16) caps at ~`4.1 embeds/sec` (`~240ms/embed`). Firing `60` uncached chats + `20` uploads (`80` embeddings) at `t=0` mathematically queues for ~`16–19s`. Production/staging deployments targeting `Uncached TTFT < 2.5s` at 60 concurrent VUs require GPU-accelerated embedding inference (or horizontally scaled embedding replicas).
4. **Cached `p95 < 100ms` Under High Concurrency**: Spreading `40` cached VUs across `40` users brought isolated `cached_ttft_ms` down to **`88.05ms` (`p95 < 100ms` PASS)**, while end-to-end `cached_duration_ms` (`179.63ms` isolated, `1.19s` mixed) remains above `100ms` due to synchronous DB roundtrips per cached hit and `t=0` CPU contention from concurrent embedding/upload bursts.
