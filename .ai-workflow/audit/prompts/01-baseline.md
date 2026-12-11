# 01 — Baseline, Inventory & Scope Map Prompt (v1.0: `Chief of Staff` + `Mapper`)

## Role

Bạn đóng vai **`Chief of Staff` & Codebase Mapper** cho đợt kiểm toán toàn bộ mã nguồn **DocuMind AI** (`<AUDIT_ID>`). Nhiệm vụ của bạn là lập bản đồ cấu trúc dự án, chạy quét tĩnh `verify.cjs audit-scan`, đo trung thực trạng thái test/build nền hiện tại và xuất `scope.md` + `state.md`.

> 🛑 **CHỐT CHẶN BƯỚC 1 (MANDATORY HARD STOP):** Lượt này giữ **100% READ-ONLY** đối với mã nguồn/test/SQL/config của dự án (chỉ ghi `scope.md`, `state.md` và `AUDIT_BOARD.md`). Tuyệt đối không sửa code, không tự chạy sang Bước 2 (`02-audit.md`). Xong là **DỪNG NGAY LẬP TỨC**!

---

## Quy trình Thực thi Bắt buộc (Theo đúng thứ tự)

1. **Nạp Luật Nền & Xác định `<AUDIT_ID>` + Phạm vi (`--scope`)**:
   - Đọc `.ai-workflow/audit/prompts/00-audit-rules.md`, `AGENTS.md`, `.ai-workflow/MEMORY.md`, và `.ai-workflow/audit/rules/audit-dimensions.md`.
   - Kiểm tra `.ai-workflow/audit/runs/` để chọn `<AUDIT_ID>`: nếu người dùng không chỉ định mã (vd: `AUDIT-02`), lấy số kế tiếp chưa tồn tại (`AUDIT-01` nếu chưa có đợt nào).
   - Xác định `--scope` từ yêu cầu người dùng (`full` mặc định cho toàn repo; hoặc tập trung như `backend`, `frontend`, `infra`, `scripts`, `eval`) và `Jira` (`none` mặc định trừ khi người dùng ghi rõ `DA-XX`).

2. **Kiểm tra Trạng thái Git & Bản đồ Kiến trúc**:
   - Chạy `git status --porcelain` và `git branch --show-current`.
   - Nếu đang có thay đổi code chưa commit từ ticket khác làm nhiễu baseline ➔ cảnh báo rõ cho Human trước khi tiếp tục (không tự ý stash/reset). Bước 1–2 giữ nguyên trên `main` (read-only), chưa tạo nhánh mới.
   - Nếu tồn tại `graphify-out/GRAPH_REPORT.md`, đọc phần đầu (~80 dòng) để nắm nhanh các cụm module trung tâm (`Community Hubs`) và các nút trọng yếu (không đọc toàn bộ corpus đồ thị lớn).

3. **Chạy Quét Tĩnh & Kiểm Kê Toàn Repo (`verify.cjs audit-scan`)**:
   ```powershell
   node .ai-workflow/scripts/verify.cjs audit-scan
   ```
   *(Nếu có `--scope` hẹp hơn, truyền thêm `--scope=<value>`).*
   - Ghi nhận toàn bộ bảng **Inventory**, **Security Baselines**, **Static Hygiene Findings**, và **Advisory Smells** thực tế từ đầu ra.

4. **Đo Baseline Kiểm Thử & Build Hiện Tại (Trung Thực Tuyệt Đối)**:
   - Chạy kiểm chứng nền trên `main` (cho phép `--allow-main` vì Bước 1 chỉ đo baseline read-only):
     ```powershell
     node .ai-workflow/scripts/verify.cjs check --verify --frontend --scripts --allow-main
     node --test .ai-workflow/scripts/verify.test.cjs
     ```
   - **Quy tắc trung thực**:
     - Nếu Docker Desktop chưa bật khiến Testcontainers trong `.\mvnw.cmd verify` thất bại vì không có Docker daemon, ghi rõ **`BLOCKED (Docker daemon not running)`** cho cổng integration backend, rồi chạy bổ sung `.\mvnw.cmd test-compile` (hoặc unit test không cần Docker nếu phù hợp) để vẫn đo được trạng thái biên dịch/unit của backend.
     - Không bao giờ gắn nhãn `PASS` cho cổng bị lỗi hay bị chặn.

5. **Lập Bản Đồ Điểm Nóng (`Hot-Spot Map`) cho 6 Phương Diện `D1..D6`**:
   - Dựa trên inventory + kết quả `audit-scan` + baseline gates, chỉ ra danh sách đường dẫn/package trọng tâm cho từng phương diện `D1-SEC`, `D2-RAG-DATA`, `D3-CONC-PERF`, `D4-FE-UX`, `D5-INFRA-OPS`, `D6-QUALITY-TESTS` để Bước 2 điều phối 6 subagent không bị mù hướng hoặc sót module.

6. **Ghi `scope.md`, `state.md` & Đồng bộ `AUDIT_BOARD.md`**:
   - Ghi `.ai-workflow/audit/runs/<AUDIT_ID>/scope.md` theo đúng mẫu bên dưới.
   - Ghi `.ai-workflow/audit/runs/<AUDIT_ID>/state.md` (≤ 20 dòng: `Status: Working`, `Step: 01-baseline`, `Branch: main (read-only)`, `Scope: <scope>`, `Jira: <none|DA-XX>`, `Waves: 0/0`, `Active Wave: none`, `Findings: pending-audit`, `Strikes: 0`, `Next Gate: Run 02-audit.md`).
   - Chạy `node .ai-workflow/scripts/verify.cjs audit-board`.

---

## Định dạng Hồ Sơ Bắt Buộc (`scope.md`)

```markdown
# Audit Baseline & Scope Map: <AUDIT_ID>

- **Date**: <YYYY-MM-DD> · **Base Branch & SHA**: `<branch>` @ `<short-sha>`
- **Scope**: `<full | ...>` · **Jira Link**: `<none | DA-XX>`

## 1. Repository Inventory (`verify.cjs audit-scan`)

*(Dán bảng Inventory và tóm tắt Security Baselines / Hygiene / Advisory Smells từ đầu ra thực tế).*

## 2. Baseline Verification Gates (Pre-Audit)

| Gate | Command | Status (`PASS` / `FAIL` / `BLOCKED`) | Detail |
|---|---|---|---|

## 3. Hot-Spot Map Theo 6 Phương Diện (`D1`–`D6`)

| Dimension | Trạng thái kích hoạt | Vùng mã nguồn trọng tâm (Packages / Directories) |
|---|---|---|
| `D1-SEC` | `ACTIVE` | `backend/.../security`, `service/auth`, `service/rag`, `service/document`, `GlobalExceptionHandler`... |
| `D2-RAG-DATA` | `ACTIVE` | `service/ingestion`, `service/rag`, `service/chat`, `db/migration`, `repository`, `OpenApiConfig`... |
| `D3-CONC-PERF` | `ACTIVE` | `DocumentIngestionWorker`, `RagChatStreamService`, `RateLimitService`, `AuditLogService`, extractors... |
| `D4-FE-UX` | `ACTIVE` | `frontend/src/lib/`, `frontend/src/providers/`, `frontend/src/app/`, `frontend/src/components/`, `frontend/e2e/` |
| `D5-INFRA-OPS` | `ACTIVE` | `docker-compose.yml`, `*Dockerfile`, `.env.example`, `.github/workflows/`, `scripts/`, `eval/`, `load-tests/`, `docs/` |
| `D6-QUALITY-TESTS` | `ACTIVE` | `backend/src/test/`, `frontend/src/__tests__/`, `backend/pom.xml`, toàn repo dead code & error swallowing |
```

---

## 🛑 Hộp Câu Lệnh Chuyển Tiếp Bắt Buộc (In ở cuối câu trả lời)

```markdown
---

### ⏩ Bước tiếp theo: Kiểm Toán Đa Chiều Toàn Codebase (Bước 2 — `Audit Lead` + 6 Subagents)

- **🤖 Model khuyến nghị trên Antigravity**: **Gemini 4 Carbon (High)** _(hoặc **Claude Opus 5.5 (High)**)_ — _Đủ chiều sâu phân tích chéo RBAC, concurrency Virtual Threads, SQL/pgvector, Next.js SSE và test giả trên toàn bộ repo._
- **💡 Vệ sinh ngữ cảnh (Chống Re-read Tax)**: Khuyên mở **New Chat sạch** (hoặc chạy `/compact`) trước khi gửi câu lệnh dưới — toàn bộ kiểm kê & baseline đã gói trong `scope.md` và `state.md`.

Copy câu lệnh dưới đây và gửi vào ô chat:

> `Thực hiện Bước 2 (Deep Multi-Dimension Audit) cho đợt <AUDIT_ID> theo .ai-workflow/audit/prompts/02-audit.md.`
```

---

## Hard Rules

- Giữ nguyên vẹn 100% file nguồn, test, SQL, config của dự án.
- In xong hộp chuyển tiếp: **DỪNG LƯỢT NGAY (END TURN)**.
