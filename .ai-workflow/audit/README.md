# DocuMind AI — Full-Codebase Audit & Fix Workflow (`/ai-audit` v1.0)

Luồng kiểm toán toàn bộ codebase đa phương diện & vá lỗi tận gốc (**6 bước chuẩn, 1 lượt = 1 bước**) dành cho **DocuMind AI** — tách biệt sạch với luồng phát triển tính năng Jira (`/ai-workflow`), dùng chung `verify.cjs`, `domain-review.md`, `MEMORY.md` và kỷ luật **Cross-Model + Token Economy**.

---

## 1. Các Lệnh Khởi Động Nhanh Trên Antigravity

| Mục đích | Câu lệnh gõ vào ô chat Antigravity |
|---|---|
| **Khởi động đợt audit toàn repo mới (Bước 1)** | `/ai-audit` *(hoặc `/ai-audit AUDIT-01`)* |
| **Audit theo phạm vi hẹp (Bước 1)** | `/ai-audit --scope=backend` *(hoặc `frontend` / `infra` / `scripts` / `eval`)* |
| **Xem bảng tiến độ các đợt audit (`AUDIT_BOARD`)** | `/ai-audit board` *(hoặc chạy terminal: `node .ai-workflow/scripts/verify.cjs audit-board`)* |
| **Kiểm tra trạng thái 1 đợt audit đang làm dở** | `/ai-audit AUDIT-01` |
| **Chạy nhanh audit gắn kèm Jira ticket (tùy chọn)** | `/ai-audit AUDIT-01 --jira DA-33` |

---

## 2. Vòng Đời 6 Bước, 6 Phương Diện & Wave Fix Loop

```text
[BẠN gõ: "/ai-audit"]
       │
       ▼
[Bước 1: Baseline & Scope Map — Chief + Mapper (01-baseline.md)]  [READ-ONLY trên main]
  • Xác định AUDIT-XX & --scope (full | backend | frontend | infra | ...)
  • Chạy `verify.cjs audit-scan` + đo baseline (`verify.cjs check --verify --frontend --scripts --allow-main`)
  • Xuất `scope.md` (Inventory, Security Baselines, Hot-Spot Map D1..D6) + `state.md`
       │
       ▼ ──► [GATE 1]: Mở New Chat sạch + Chọn Model Tier S (Gemini 4 Carbon / Claude Opus 5.5)
[Bước 2: Deep Multi-Dimension Audit — Audit Lead + 6 Subagents (02-audit.md)]  [READ-ONLY]
  • Khởi chạy song song tối đa 6 `research` subagents (`D1-SEC` .. `D6-QUALITY-TESTS`)
  • Audit Lead mở đọc trực tiếp `file:line` kiểm chứng 100% findings (Evidence Bar)
  • Khử trùng lặp ➔ xếp hạng `P0`..`P3` (mã `A01-01...`) ➔ `audit-report.md` + `state.md`
       │
       ▼ ──► [GATE 2]: Human Triage (chọn `P0+P1`, Wave, hoặc bỏ qua mã không cần sửa)
[Bước 3: Triage & Fix Wave Plan — Architect (03-triage-plan.md)]
  • Chia findings đã duyệt thành các Fix Waves ít xung đột merge
  • Tạo nhánh sạch từ `main` (`bugfix/audit-01-wave1-...` hoặc `chore/audit-...`)
  • Gắn Canonical Examples từ `MEMORY.md` + cờ Escalation (Flyway/Dependencies) ➔ `fix-plan.md`
       │
       ▼ ──► [GATE 3]: Duyệt Wave hiện tại ➔ Mở New Chat sạch + Đổi Model Engineer
[Bước 4: Root-Cause Fix — Engineer (04-fix.md)]
  • Đọc gọn `state.md` + `fix-plan.md` + chỉ các khối `A01-xx` thuộc Active Wave
  • TDD (`Red -> Green`): viết regression test thật trước ➔ vá gốc tối thiểu (`ponytail` + `Comment-Sicko`)
  • Chạy `verify.cjs check --verify ...` + cầu chì `2-Strike` ➔ `fix-report.md`
       │
       ▼ ──► [GATE 4]: BẮT BUỘC mở New Chat sạch + Đảo sang họ Model đối lập (Gemini ↔ Claude)
[Bước 5: Cross-Model Re-Audit & Final Gate — Final Checker + OPS (05-verify.md)]  [READ-ONLY]
  • Đọc full `git diff <merge-base>` + file mới `??` via `verify.cjs diff`
  • Tái xác minh từng finding `RESOLVED/UNRESOLVED` + quét hồi quy `D1..D6`
  • Chạy thật `verify.cjs audit-scan` + `verify.cjs check --verify ...` + 4-Step Prevention Audit
       │
   ┌───┴────────────────────────────────────────────────────────┐
   │ CHANGES REQUESTED (Strikes < 2)                            │ READY FOR DELIVER
   ▼ (quay lại Bước 4; Strikes >= 2 -> Blocked)                 ▼
                                                     [Bước 6: Deliver & Hardening (06-deliver.md)]
                                                       • 6.1 Pre-commit (`verify.cjs diff` + `MEMORY.md` + optional `docs/`)
                                                       • 6.2 Atomic Commits theo tầng (không `git add -A`)
                                                       • 6.3 Push ➔ 6.4 `gh pr create` ➔ 6.5 Sync `AUDIT_BOARD.md` (& Jira nếu gắn)
                                                       • Nếu còn Wave PENDING: cập nhật `state.md` mở đường sang Wave kế tiếp!
```

---

## 3. Tổng Quan 6 Phương Diện Kiểm Toán (`audit-dimensions.md`)

| Mã | Phương diện | Trọng tâm kiểm tra trên DocuMind AI |
|---|---|---|
| **`D1-SEC`** | Security, Auth, Vector RBAC & Cache Isolation | JWT/Refresh `FOR UPDATE`, Redis blacklist fail-closed `503`, `SecurityContextHolder` -> `RbacVectorFilterFactory`, Dual-Layer RBAC, Preview Token live revocation, L1/L2 Cache scope + `scope_version`, ZIP-bomb/XSS/SSRF/Secrets |
| **`D2-RAG-DATA`** | RAG Pipeline, Data Integrity, SQL/Flyway & API | Ingestion staging/PDF `NO_OCR`/NFC/`512/100`/zero-null `V7`, Hybrid FTS+pgvector `V9`, deterministic `SAFE_REFUSAL_MESSAGE`, Citations `docVersion`, SSE ordering & `streamUsage`, Flyway vs JPA (`open-in-view=false`), `audit_logs`, OpenAPI |
| **`D3-CONC-PERF`** | Concurrency, Virtual Threads, Leaks & Scale | Virtual Thread pinning (`synchronized` + I/O), HikariCP starvation khi SSE/MinIO, TOCTOU races, lock-order deadlocks, Windows file lock `InputStream`/`PDDocument`/temp file, unbounded queues, N+1 SQL, k6 gaps |
| **`D4-FE-UX`** | Frontend Next.js, SSE Client, UX, A11y & E2E | RAM-only token + `navigator.locks` refresh, `ReadableStream` SSE (`controller.signal.aborted`, `reader.cancel()`), Markdown XSS, `CitationDrawer` live preview gating, Documents polling, 3-role Admin RBAC, a11y, Playwright `--headed` |
| **`D5-INFRA-OPS`** | Infra, Docker, CI/CD, Ops Scripts, Eval & Docs | `docker-compose.yml`, `*Dockerfile`, FlintFlow port coexistence (`5432`, `6380`, `9000/9001`, `8081`, `3002`, `11434`), `.env.example` vs `application*.yml`, CI parity, `scripts/*` (`AbortSignal.timeout`), `eval/*`, `load-tests/*`, `docs/*` drift |
| **`D6-QUALITY-TESTS`** | Test Authenticity, Dead Code & Lean | Integration mocks giả (che lỗi PG/Redis/MinIO), thiếu negative paths `401..503`, JaCoCo blind spots, dead code (`grep` toàn repo), exception bị nuốt, trùng lặp rule, AI slop (`Comment-Sicko` + `Ponytail`) |

---

## 4. Công Cụ CLI Kiểm Chứng (`verify.cjs`)

```powershell
# 1. Quét kiểm kê + Security Baselines + Hygiene + Advisory Smells toàn repo:
node .ai-workflow/scripts/verify.cjs audit-scan
node .ai-workflow/scripts/verify.cjs audit-scan --scope=backend

# 2. Đồng bộ bảng theo dõi các đợt audit (.ai-workflow/AUDIT_BOARD.md):
node .ai-workflow/scripts/verify.cjs audit-board

# 3. Kiểm tra phạm vi diff & hygiene của Wave hiện tại:
node .ai-workflow/scripts/verify.cjs diff

# 4. Chạy trọn bộ Quality Gates (Backend + Frontend + Node Ops Scripts; thêm --e2e <spec> cho Playwright --headed):
node .ai-workflow/scripts/verify.cjs check --verify --frontend --scripts
```

---

## 5. Chiến Lược Chọn Model & Cắt Lịch Sử Chat (`Cross-Model`)

| Bước | Vai trò | Model Khuyên Dùng Số 1 | Phương Án Tiết Kiệm | Ngữ Cảnh Chat |
|---|---|---|---|---|
| **Bước 1: Baseline** | `Chief` + `Mapper` | **Gemini 4 Argon (High)** | **Gemini 4 Hydrogen (High)** | Mở chat mới cho mỗi đợt `AUDIT-XX` |
| **Bước 2: Audit** | `Audit Lead` + 6 Subagents | **Gemini 4 Carbon (High)** hoặc **Claude Opus 5.5 (High)** | **Gemini 4 Carbon (Medium)** | **Bắt buộc mở New Chat sạch** |
| **Bước 3: Triage & Plan** | `Architect` | **Gemini 4 Argon (High)** | **Claude Sonnet 5.5 (High)** | Mở New Chat sạch (hoặc `/compact`) |
| **Bước 4: Fix** | `Engineer` | **Claude Sonnet 5.5 (High/Medium)** *(hoặc **Orchestrator Carbon**)* | **Gemini 4 Argon (High)** | **Mở New Chat sạch** (chỉ nạp `state.md` + `fix-plan.md` + Active Wave) |
| **Bước 5: Verify** | `Final Checker` + `OPS` | **Đảo họ Tier S đối lập Bước 4:**<br>• Bước 4 Claude ➔ **Gemini 4 Carbon (High)**<br>• Bước 4 Gemini ➔ **Claude Opus 5.5 (High)** | **Gemini 4 Argon (High)** | **Bắt buộc mở New Chat sạch** |
| **Bước 6: Deliver** | `Release & Memory` | **Gemini 4 Hydrogen (Medium/High)** | **Gemini 3.8 Flash (High)** | Dùng ngay chat hiện tại |

---

## 6. Cấu Trúc Thư Mục `.ai-workflow/audit/`

```text
DocuMind-AI/
├── .agents/
│   └── skills/
│       └── ai-audit/
│           └── SKILL.md                           # Slash router `/ai-audit`
└── .ai-workflow/
    ├── AUDIT_BOARD.md                             # Bảng 5 trạng thái tự động đồng bộ (gitignored)
    ├── MEMORY.md                                  # Bộ nhớ dài hạn dùng chung (tracked in Git)
    ├── scripts/
    │   ├── verify.cjs                             # CLI: diff | check | board | audit-scan | audit-board
    │   └── verify.test.cjs                        # Unit tests cho verify.cjs
    └── audit/
        ├── README.md                              # Cẩm nang vận hành `/ai-audit` (tracked in Git)
        ├── rules/
        │   └── audit-dimensions.md                # Playbook 6 phương diện D1..D6 + Evidence Bar
        ├── prompts/                               # 7 file quy trình chuẩn v1.0 (tracked in Git)
        │   ├── 00-audit-rules.md
        │   ├── 01-baseline.md
        │   ├── 02-audit.md
        │   ├── 03-triage-plan.md
        │   ├── 04-fix.md
        │   ├── 05-verify.md
        │   └── 06-deliver.md
        └── runs/
            ├── .gitkeep                           # Giữ khung thư mục trên Git
            └── AUDIT-01/                          # Hồ sơ nháp từng đợt audit (gitignored)
                ├── state.md                       # Gói bàn giao gọn ≤ 20 dòng
                ├── scope.md
                ├── audit-report.md
                ├── fix-plan.md
                ├── fix-report.md
                ├── final-audit.md
                └── deliver.md
```
