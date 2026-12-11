# Shared Rules — DocuMind AI Full-Codebase Audit & Fix (`AUDIT-*` v1.0)

Quy tắc kỷ luật bắt buộc cho toàn bộ 6 bước trong `.ai-workflow/audit/` — luồng tìm và sửa lỗi toàn bộ codebase đa phương diện của **DocuMind AI**, độc lập với luồng Jira feature (`/ai-workflow DA-*`) nhưng tái sử dụng hạ tầng `verify.cjs`, `domain-review.md`, `MEMORY.md` và kỷ luật **Cross-Model + Token Economy**.

---

## 1. Thứ Tự Source of Truth & Luật "Fetch, Never Remember"

Luôn ưu tiên từ trên xuống dưới và **đọc trực tiếp nguồn sống** thay vì nhớ lại phiên cũ:

1. **Non-Negotiable Invariants trong `AGENTS.md`**: Java 21 + Spring Boot 3.4 + Spring AI 1.0+ GA, Mandatory Vector RBAC (`SecurityContextHolder` -> `Filter.Expression`), Deterministic Refusal (`"Không tìm thấy thông tin trong tài liệu nội bộ"`), Citations + SSE, Async Virtual Threads Ingestion (`<= 50MB`), Redis Cache scoping + Bucket4j + Audit Logs, Testcontainers `>= 75%`, Playwright `--headed`, dải cổng né `flintflow-*`.
2. **Live Code, Schema, Tests & CI Thực tế**: `backend/pom.xml`, `backend/src/main/resources/db/migration/V*.sql`, `frontend/package.json`, `docker-compose.yml`, `.github/workflows/ci.yml` và kết quả chạy `verify.cjs`.
3. **Audit Playbook & Domain Checklist**: `.ai-workflow/audit/rules/audit-dimensions.md` (`D1-SEC`..`D6-QUALITY-TESTS`) + `.ai-workflow/rules/domain-review.md`.
4. **Hồ Sơ Đợt Audit Hiện Tại**: `.ai-workflow/audit/runs/<AUDIT_ID>/` (`scope.md`, `audit-report.md`, `fix-plan.md`, `fix-report.md`, `final-audit.md`, `state.md`).
5. **Shared Persistent Memory** (`.ai-workflow/MEMORY.md`): `Decisions`, `Canonical Sources`, `Lessons`.

---

## 2. Kiến Trúc Vai Trò, Kỷ Luật 1 Lượt = 1 Bước & Ranh Giới Dừng

Mỗi lượt chỉ đóng **đúng 1 vai trò cho 1 bước**, ghi artifact + cập nhật `state.md` + chạy `node .ai-workflow/scripts/verify.cjs audit-board`, in **Hộp Chuyển Tiếp** rồi **DỪNG LƯỢT NGAY (END TURN)**:

| Bước | Vai trò | Chế độ Code | Đầu ra bắt buộc trong `audit/runs/<AUDIT_ID>/` | Ranh giới dừng (Undo-Priced Gate) |
|---|---|---|---|---|
| **Bước 1: Baseline** | `Chief of Staff` + `Mapper` | **READ-ONLY** (trên `main`) | `scope.md`, `state.md` | Chỉ quét `verify.cjs audit-scan`, lập bản đồ module & đo baseline tests; không sửa code |
| **Bước 2: Audit** | `Audit Lead` + tối đa `6` `research` subagents | **READ-ONLY** (trên `main`) | `audit-report.md`, `state.md` | Khảo sát song song 6 phương diện `D1..D6`, đối chứng `file:line`, xếp hạng `P0..P3`; không sửa code |
| **Bước 3: Triage & Plan** | `Architect` (+ Human Triage Gate) | **Tạo nhánh từ `main`** (chưa sửa code) | `fix-plan.md`, `state.md` | Chốt phạm vi từ Human, chia **Fix Waves** ít xung đột, tạo nhánh sạch & lập plan TDD |
| **Bước 4: Fix** | `Engineer` (Wave hiện tại) | **WRITE** (Code + Tests) | `fix-report.md`, `state.md` | Vá tận gốc + regression tests cho đúng Wave hiện tại + `verify.cjs check --verify`; không commit |
| **Bước 5: Verify** | `Final Checker` + `OPS` Prevention | **READ-ONLY** | `final-audit.md`, `state.md` | Đọc full diff (`merge-base`), chạy thật `verify.cjs check --verify` + `audit-scan` + Prevention Audit; không sửa code |
| **Bước 6: Deliver** | `Release & Memory Keeper` | **Git + Docs/Memory** | `deliver.md`, `state.md` (+ `MEMORY.md`) | Thực thi tuần tự: **6.1 Pre-commit ➔ 6.2 Atomic Commits ➔ 6.3 Push ➔ 6.4 PR ➔ 6.5 Optional Jira & Audit Board** |

---

## 3. Quy Ước Mã Đợt (`AUDIT-XX`), Nhánh Git & Jira Tùy Chọn

1. **Mã Đợt (`AUDIT_ID`)**: Định dạng `AUDIT-01`, `AUDIT-02`, ... (auto-tăng số lớn nhất trong `.ai-workflow/audit/runs/` nếu người dùng không truyền cụ thể).
2. **Jira mặc định là Độc lập (`Jira: none`)**:
   - Mặc định **không** tạo hay gọi Jira cho `/ai-audit`.
   - Chỉ gắn `Jira: DA-XX` nếu người dùng chủ động truyền mã ticket (ví dụ `/ai-audit AUDIT-01 --jira DA-33`). Khi có `DA-XX`, Bước 3/6 có thể đồng bộ Jira qua `jira-cwb` tương tự `/ai-workflow`.
3. **Quy ước Nhánh Git (tạo ở Bước 3 sau khi qua cổng Audit)**:
   - Bước 1 và Bước 2 luôn chạy **read-only** trên `main` (hoặc nhánh sạch hiện có, không tạo commit).
   - Ở Bước 3, kiểm tra `git status --porcelain` sạch rồi tạo nhánh mới từ `main`:
     - Mặc định: `bugfix/audit-<số>-<slug>` hoặc `chore/audit-<số>-<slug>` (vd: `bugfix/audit-01-wave1-security-rag`; chấp nhận tiền tố `bugfix/`, `chore/`, `docs/`, `audit/` với `audit-<số>-...`).
     - Nếu người dùng gắn `--jira DA-XX`: dùng `bugfix/da-<số>-<slug>` như `/ai-workflow`.
   - **Cấm tuyệt đối** tiền tố `codex/` hay `feature/`, và không push thẳng lên `main`.

---

## 4. Thang Mức Độ (`P0`–`P3`), Mã Lỗi (`A01-XX`) & Thanh Bằng Chứng

- **Thang ưu tiên**:
  - **`P0-CRITICAL`**: Lộ dữ liệu chéo phòng ban / `CONFIDENTIAL`, bypass RBAC/JWT/cache isolation, lỗi ghi mất dữ liệu, lỗi biên dịch/build gãy, lộ secret thật, hoặc crash chắc chắn dưới tải bình thường.
  - **`P1-HIGH`**: Sai lệch logic nghiệp vụ cốt lõi (RAG refusal, citations, SSE ordering, ingestion state), rò rỉ file/connection/Virtual Thread pinning, lỗi concurrency/TOCTOU, test integration mock giả che lỗi thật, lỗ hổng XSS/DoS.
  - **`P2-MEDIUM`**: Lỗi biên (`null`/empty/timeout/429), sai lệch OpenAPI/RFC 9110/FE UX state, vấn đề hiệu năng N+1 hoặc thiếu chỉ mục, sai lệch CI/ops script/docs quan trọng, dead code/trùng lặp logic gây dễ hỏng.
  - **`P3-LOW`**: Dọn dẹp an toàn, thiếu test phụ trợ không khẩn cấp, AI slop / `Comment-Sicko` / refactoring nhỏ (`ponytail`).
- **Mã finding ổn định**: `A<số-đợt>-<stt>` (vd: đợt `AUDIT-01` dùng `A01-01`, `A01-02`...). Mã này giữ nguyên xuyên suốt từ `audit-report.md` ➔ `fix-plan.md` ➔ `fix-report.md` ➔ `final-audit.md` ➔ commit/PR.
- **Thanh Bằng Chứng (Evidence Bar)**: Mỗi finding **bắt buộc** có `file:line`, khối `FAILED` (vi phạm quy tắc/hợp đồng nào), `SAW` (kịch bản & input cụ thể gây lỗi trong code thực tế), `FIX` (thay đổi tối thiểu an toàn). Loại bỏ suy đoán mơ hồ.

---

## 5. Gói Bàn Giao Gọn `state.md` (≤ 20 dòng) & Đồng Bộ `AUDIT_BOARD.md`

Mọi bước 1–6 phải tạo/cập nhật `.ai-workflow/audit/runs/<AUDIT_ID>/state.md` (≤ 20 dòng) theo đúng 5 trạng thái chuẩn (`Todo` | `Working` | `Blocked` | `Ready for Review` | `Done`):

```markdown
# Audit Handoff State: <AUDIT_ID>

- **Status**: <Todo | Working | Blocked | Ready for Review | Done>
- **Step**: <01-baseline | 02-audit | 03-triage-plan | 04-fix | 05-verify | 06-deliver>
- **Branch**: `<main (read-only) | bugfix/audit-01-...>`
- **Scope**: <full | backend | frontend | infra | ...>
- **Jira**: <none | DA-XX>
- **Waves**: <0/0 | 1/2 | 2/2>
- **Active Wave**: <Wave 1: P0+P1 Security/RAG | none>
- **Findings**: <total=N, P0=a, P1=b, P2=c, P3=d | pending-audit>
- **Changed Files**: <danh sách gọn các file M/A/D/?? hiện tại hoặc "none">
- **Strikes**: <0 | 1 | 2>
- **Open Findings**: <A01-01, A01-02 | none>
- **Next Gate**: <Hành động tiếp theo cần thực hiện>
```

Cuối mỗi bước, chạy `node .ai-workflow/scripts/verify.cjs audit-board` để đồng bộ `.ai-workflow/AUDIT_BOARD.md` (đã được `.gitignore` che chắn). Khuyến khích mở **New Chat sạch** (hoặc `/compact`) ở mọi ranh giới chuyển bước.

---

## 6. Công Cụ Kiểm Chứng Chuẩn (`verify.cjs`) & Cầu Chì `2-Strike`

```powershell
# 1. Quét kiểm kê toàn repo + Security Baselines + Hygiene + Advisory Smells (<1s):
node .ai-workflow/scripts/verify.cjs audit-scan
# (Hoặc thu hẹp: node .ai-workflow/scripts/verify.cjs audit-scan --scope=backend)

# 2. Xem phạm vi diff Wave hiện tại (merge-base main HEAD + uncommitted + ??):
node .ai-workflow/scripts/verify.cjs diff

# 3. Chạy kiểm chứng toàn bộ (Backend Unit + Testcontainers + JaCoCo >= 75% + Frontend + Scripts):
node .ai-workflow/scripts/verify.cjs check --verify --frontend --scripts
# (Thêm --e2e <spec> để chạy Playwright --headed; thêm --allow-main khi chạy baseline ở Bước 1)

# 4. Đồng bộ bảng theo dõi các đợt audit (.ai-workflow/AUDIT_BOARD.md):
node .ai-workflow/scripts/verify.cjs audit-board
```

- **2-Strike Circuit Breaker**: Trong Bước 4 hoặc giữa vòng Bước 5 ↔ Bước 4, nếu cùng một lỗi hoặc cách vá thất bại **2 lần liên tiếp**, tăng `Strikes: 2`, đặt `Status: Blocked` trong `state.md`, chạy `node .ai-workflow/scripts/verify.cjs audit-board` và dừng báo Human kèm 2 phương án xử lý rõ ràng.
- **Gate Priced by Undo Cost**: Không tự ý thêm Flyway migration (`V<N>__*.sql`) hoặc dependency mới (`pom.xml` / `package.json`) chưa được Human duyệt trong `fix-plan.md`. Không báo `PASS` cho cổng chưa chạy thật (nếu Docker Desktop tắt khiến Testcontainers không chạy được, ghi rõ `BLOCKED (Docker daemon not running)`).

---

## 7. Mẫu Hộp Chuyển Tiếp Bắt Buộc (Mandatory Hand-off Box)

Cuối mỗi lượt từ Bước 1 đến Bước 5, in đúng mẫu hộp sau rồi **DỪNG LƯỢT NGAY (`END TURN`)**:

```markdown
---

### ⏩ Bước tiếp theo: [Tên bước & Vai trò kế tiếp]

- **🤖 Model khuyến nghị trên Antigravity**: **[Model ưu tiên 1]** _(hoặc [Model thay thế])_ — _[Lý do 1 câu]_
- **💡 Vệ sinh ngữ cảnh (Chống Re-read Tax)**: [Khuyên mở **New Chat sạch** (hoặc chạy `/compact`) rồi dán câu lệnh dưới — trạng thái đã lưu gọn trong `.ai-workflow/audit/runs/<AUDIT_ID>/state.md`]

Copy câu lệnh dưới đây và gửi vào ô chat:

> `[Câu prompt tự thân đầy đủ chứa <AUDIT_ID> và đường dẫn .ai-workflow/audit/prompts/...]`
```
