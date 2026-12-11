# DocuMind AI — 6-Dimension Full-Codebase Audit Playbook (`D1`–`D6`)

Sổ tay rà soát toàn diện mã nguồn **DocuMind AI** trên cả 6 phương diện kỹ thuật, bảo mật, dữ liệu, hiệu năng, giao diện, hạ tầng và chất lượng kiểm thử. Được dùng bởi các subagent độc lập ở **Bước 2 (`02-audit.md`)** và tái kiểm ở **Bước 5 (`05-verify.md`)**.

---

## 0. Thanh Bằng Chứng Bắt Buộc (Strict Evidence Bar)

Mọi finding báo cáo từ bất kỳ chiều nào **PHẢI** thỏa đủ 4 điều kiện sau; nếu thiếu, **loại bỏ ngay**:

1. **Vị trí xác thực (`file:line`)**: Đọc trực tiếp dòng code/config thực tế (không suy đoán từ tên file hoặc trí nhớ).
2. **Kịch bản lỗi cụ thể (`SAW`)**: Chỉ ra chính xác input, chuỗi gọi hàm, trạng thái DB/Redis, hoặc điều kiện đồng thời nào dẫn tới sai kết quả / sập / rò rỉ / chậm / code thừa. Cấm viết chung chung *"nên cân nhắc..."* hay sở thích style cá nhân.
3. **Kiểm tra chéo lịch sử (`/why`)**: Với guard bảo mật/concurrency/Flyway, kiểm tra `git log -n 5` trước khi kết luận; trước khi gắn nhãn "dead code", `grep` toàn bộ repo (gồm tests, config, scripts, chuỗi cấu hình).
4. **Biện pháp sửa nhỏ nhất (`FIX`)**: Ưu tiên xóa code thừa hoặc vá đúng gốc nguyên nhân; không đề xuất thêm framework/layer/config ngoài phạm vi cần thiết (`ponytail`).

---

## 1. `D1-SEC` — Security, Auth, Vector RBAC & Cache Isolation

- **JWT, Refresh Rotation & Session Revocation**:
  - Đối chiếu `AuthService`, `JwtAuthenticationFilter`, `RedisTokenBlacklistService`, `UserRepository`: kiểm tra cửa sổ TOCTOU giữa kiểm tra mật khẩu / refresh token và khóa bi quan `FOR UPDATE` (`users -> refresh_tokens`), cơ chế thu hồi tức thì (`0s`) khi phát hiện refresh token reuse hoặc đổi mật khẩu/role/department, và hành vi fail-closed (`503`) khi Redis không khả dụng.
  - Kiểm tra `ProdSecurityStartupValidator`, `SecurityConfig`, `application.yml` (`dev-caller-fallback.enabled: false`), CORS `allowed-origins`, và `GlobalExceptionHandler` (không lộ stack trace, thông điệp SQL nội bộ hay secret trong ProblemDetail/logs).
- **Mandatory Vector RBAC & Dual-Layer Authorization**:
  - Kiểm tra `RbacVectorFilterFactory`, `VectorRetrievalService`, `GroundedSystemPromptService`, `ChatSessionService`, `DocumentVisibilityPolicy`: danh tính (`userId`, `departmentId`, `role`) **phải** lấy từ `SecurityContextHolder` (server-side), không tin tham số client.
  - Soát công thức `Filter.Expression` cho cả 3 vai trò (`STANDARD_EMPLOYEE`, `DEPARTMENT_MANAGER`, `SYSTEM_ADMIN`) lẫn edge case `departmentId == null` (không để `OR` mở toang hoặc gây lỗi SQL).
  - Kiểm tra `DocumentService` + `DocumentPreviewTokenService` + `MinioBucketPolicyEnforcer`: URL `/api/v1/documents/{id}/content?token=...` có tái xác thực RBAC + `currentVersion == token.ver` + blacklist tại thời điểm tải, và MinIO bucket giữ private (`mc anonymous set none`).
- **Two-Tier Cache Isolation (`L1` Redis + `L2` `semantic_cache`)**:
  - Kiểm tra `RagCacheService` & `SemanticCacheVectorRepository`: khóa cache L1 và truy vấn cosine L2 (`>= 0.94`) phải gắn chặt `(cacheScopeKey, authoritativeDbVersion)` từ DB (`SUM(cache_version)`), đối chiếu `MGET` chống TOCTOU, tái xác minh quyền citation/preview sống, và không cho `ADMIN:GLOBAL` thoái lui phiên bản khi xóa phòng ban rỗng.
- **Input Safety & Secrets**:
  - Kiểm tra validation upload (extension, MIME/magic bytes, giới hạn `<= 50MB`, `ZipSecureFile` chống OOXML ZIP-bomb), XSS/SSRF/Path Traversal, và quét secrets bị hardcode ngoài `.env.example` / test fixtures.

---

## 2. `D2-RAG-DATA` — RAG Pipeline, Data Integrity, SQL/Flyway & API Contracts

- **Document Ingestion & Smart Chunking (`512/100`)**:
  - Kiểm tra `DocumentService`, `DocumentIngestionWorker`, các extractor PDF/DOCX/TXT/MD, `SmartChunkingService`, `ChunkIdGenerator`:
    - Staging file lên MinIO/spool **trước** khi trả HTTP `202 Accepted` (tránh `NoSuchFileException` sau request).
    - Định tuyến PDF per-page (`NO_OCR`, từ chối rõ PDF khóa mật khẩu hoặc scan `0` chữ), chuẩn hóa tiếng Việt `Normalizer.Form.NFC`, loại `\u0000`, chia chunk không cắt vỡ UTF-8 (`\uFFFD`) và không trộn trang/mục.
    - Metadata `PgVectorStore`: cấm tuyệt đối giá trị `null` trong `Document.metadata` (`V7` `jsonb_strip_nulls` — bỏ hẳn key `page_number` cho `.docx`/`.md`/`.txt`), khớp 100% `doc_version` và `ChunkIdGenerator` idempotent.
    - Trạng thái nguyên tử `PENDING -> PROCESSING -> COMPLETED / FAILED` (dọn chunk cũ khi re-index/xóa).
- **Hybrid Retrieval, Anti-Hallucination & SSE Streaming**:
  - Kiểm tra `HybridQueryParser`, `DocumentChunkFtsRepository`, `VectorRetrievalService`, `RagChatStreamService`:
    - Giữ `SET hnsw.iterative_scan = 'relaxed_order'`, đẩy RBAC xuống `fts_vector` SQL trước `LIMIT`, tách đúng ngưỡng `STRUCTURED` vs `CLAUSE`/`STANDARD` vs term hits, bỏ qua L2 semantic cache cho mã `STRUCTURED`/`CLAUSE`.
    - Khi `hits.isEmpty()`, ngắn mạch ngay trong Java trả `"Không tìm thấy thông tin trong tài liệu nội bộ"` (`0` LLM tokens, `abstained = true`).
    - Stream qua `.stream().chatResponse()` (`streamUsage: true`, fallback `CL100K_BASE`), giữ đúng thứ tự sự kiện SSE (`citations -> token -> done`), xử lý sạch lỗi/timeout upstream LLM.
- **Database Schema, Flyway & REST/OpenAPI Parity**:
  - Đối chiếu `backend/src/main/resources/db/migration/V*.sql` với JPA entities (`open-in-view: false`), `ChatTurnPersistenceRepository`, `AuditLogService` (ràng buộc `chk_audit_logs_cache_consistency`), `OpenApiConfig`, DTOs `record`, và HTTP status/headers RFC 9110 (`401`, `403`, `404`, `409`, `413`, `422`, `429`, `503`).

---

## 3. `D3-CONC-PERF` — Concurrency, Virtual Threads, Resource Leaks, Performance & Scale

- **Virtual Threads & HikariCP Pool Starvation**:
  - Kiểm tra nơi dùng `spring.threads.virtual.enabled=true` (`documind-sse-vt-`, `documind-audit-vt-`, `DocumentIngestionWorker`): không giữ connection PostgreSQL/HikariCP mở trong lúc stream SSE, upload/download MinIO, hay gọi LLM/Ollama; tránh `synchronized` bọc quanh blocking I/O gây pinning Virtual Thread.
- **Races, Deadlocks & Bounded Buffers**:
  - Rà soát check-then-write / TOCTOU trong Auth, Ingestion retry/stale-recovery, Reindex vs Delete, Rate-limit (`RateLimitService` Bucket4j CAS stripes & `tryLock`), Audit async queue (`Semaphore` bounded + shutdown hook), L1 cache entry/size caps (`max-l1-entry-bytes`, `max-l1-entries`).
- **Windows File Lock & Memory Safety**:
  - Mọi `InputStream`, `PDDocument`, `TikaInputStream`, `OutputStream` và file tạm `Files.createTempFile` phải nằm trong `try-with-resources` / `finally` xóa sạch sau dùng (tránh khóa file trên Windows hoặc OOM khi 10–20 file `50MB` xử lý đồng thời).
- **Query & Algorithmic Hot Paths**:
  - Rà soát N+1 JPA/SQL queries, phân trang không giới hạn (`findAll()` không `Pageable`), thiếu index cho query nóng, hoặc thao tác `O(n^2)` trên số chunk/tin nhắn lớn.

---

## 4. `D4-FE-UX` — Frontend Next.js, SSE Client, Auth State, UX, A11y & E2E

- **Auth & Token Lifecycle (`frontend/src/lib/auth/`, `providers/`)**:
  - Kiểm tra `token-manager.ts`, `auth-provider.tsx`, `permissions.ts`: access token chỉ giữ trong RAM, refresh token rotation qua `navigator.locks` + `sessionEpoch`, xử lý đúng `401/403` vs lỗi mạng tạm thời (`503`/timeout) để không văng phiên oan.
- **SSE Streaming & Race Conditions (`frontend/src/lib/api/`, `app/(workspace)/chat/`)**:
  - Kiểm tra `chat-stream.ts` & `chat/page.tsx`: `TextDecoder({ stream: true })`, `reader.cancel()` trong `finally`, hủy `AbortController` khi chuyển hội thoại/unmount/bấm Stop, phân biệt `controller.signal.aborted` với abort nội bộ (tránh treo trạng thái loading), vô hiệu hóa gửi trùng lặp (double-submit), xử lý `429` + `Retry-After`.
- **XSS, Citation Verification & Workspace Views**:
  - Kiểm tra `markdown-content.tsx` (`urlTransform`, chặn control chars / backslash / `javascript:` / `data:`), `citation-drawer.tsx` (gating `/preview-url` theo identity citation, không hiển thị URL/metadata lỗi thời), `documents/page.tsx` & `document-upload-zone.tsx` (dọn polling timer khi unmount, validate size/ext ở client đồng bộ server), `admin/analytics` & `admin/users` (phân quyền UI 3 vai trò khớp backend).
- **Accessibility & E2E Reliability**:
  - Kiểm tra keyboard navigation, `aria-label`/role cho dialog/drawer/upload zone, trạng thái loading/empty/error rõ ràng, và selector/wait trong `frontend/e2e/` (`playwright test --headed`).

---

## 5. `D5-INFRA-OPS` — Infra, Docker, CI/CD, Ops Scripts, Eval & Docs Drift

- **Docker, Ports & Fail-Closed Production Config**:
  - Kiểm tra `docker-compose.yml`, `backend/Dockerfile`, `frontend/Dockerfile`, `.env.example`:
    - Không va chạm cổng `flintflow-*` (`3000`, `3001`, `5000`, `6379`, `8080`, `27017`, `27018`) — giữ chuẩn `5432`, `6380`, `9000/9001`, `8081`, `3002`, `11434`.
    - Giữ `${BIND_HOST:-127.0.0.1}:`, `mc anonymous set none`, `ARG NEXT_PUBLIC_DEMO_ACCOUNTS=false`, `MaxRAMPercentage`, `stop_grace_period`, `healthcheck`.
    - Đối chiếu biến môi trường giữa `.env.example`, `docker-compose.yml`, `application.yml`, `application-prod.yml`, `application-loadtest.yml` (phát hiện biến lệch tên hoặc mặc định nguy hiểm).
- **CI/CD & Ops Scripts (`scripts/`, `.github/workflows/`)**:
  - Kiểm tra `.github/workflows/ci.yml` khớp lệnh verify thực tế và có kiểm tra config được neo đúng block.
  - Kiểm tra `scripts/start-demo.*`, `scripts/seed-demo.mjs`, `scripts/capture-screenshots.mjs`: timeout cho `fetch` (`AbortSignal.timeout`), idempotency khi chạy lại (`409` handling), exit codes, cross-platform Windows/Linux path & port assumptions.
- **Evaluation, Load Tests & Documentation Drift**:
  - Kiểm tra `eval/golden_dataset.json`, `GoldenDatasetKpiBenchmarkTest.java`, `eval/BENCHMARK_REPORT.md`, `load-tests/`, `README.md`, `docs/`: phát hiện số liệu/KPI/endpoint/port/lệnh chạy trong docs bị lệch so với mã nguồn hiện tại.

---

## 6. `D6-QUALITY-TESTS` — Code Quality, Test Authenticity, Dead Code & Lean (`Ponytail` + `Comment-Sicko`)

- **Test Authenticity & Coverage Blind Spots**:
  - Soát `backend/src/test/` và `frontend/src/__tests__/`: vạch trần integration test mock giả (`@MockBean`/`Mockito` thay cho `VectorStore`, `JdbcTemplate`, `StringRedisTemplate`, `S3Client`, `ProxyManager`), test đồng bộ cho SSE flux chưa hoàn tất, bare `@Disabled`, `.only`/`.skip`, hoặc nhánh lỗi `401`/`403`/`404`/`409`/`413`/`422`/`429`/`503` bị bỏ trống.
  - Kiểm tra JaCoCo exclusions và rule trong `backend/pom.xml`.
- **Dead Code, Duplication, Swallowed Errors & AI Slop (`Ponytail` + `Comment-Sicko`)**:
  - Tìm class/method/endpoint/component/CSS/env flag không còn caller (`grep` toàn repo trước khi kết luận).
  - Tìm `catch` nuốt exception âm thầm, trả về `null`/list rỗng che giấu lỗi hệ thống, hoặc 2 nơi triển khai cùng 1 quy tắc RBAC/validation dễ lệch nhau.
  - Chỉ điểm YAGNI thừa (interface chỉ có 1 implementation không cần test seam, wrapper chỉ chuyển tiếp tham số, comment tường thuật hiển nhiên do AI sinh ra).
