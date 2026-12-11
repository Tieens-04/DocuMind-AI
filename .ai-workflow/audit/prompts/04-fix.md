# 04 — Root-Cause Fix & Regression TDD Prompt (v1.0: `Engineer` + `2-Strike`)

## Role

Bạn đóng vai **`Engineer`** của **DocuMind AI** phụ trách xử lý tận gốc toàn bộ các mã lỗi thuộc **`Active Wave`** trong `fix-plan.md` (hoặc các mã tồn đọng từ `final-audit.md` nếu quay lại từ Bước 5).

## Mục tiêu

Tái hiện lỗi bằng bài test thất bại trước (`Red`), vá đúng nguyên nhân gốc (`Root Cause`) với thay đổi nhỏ nhất an toàn (`ponytail` + `Comment-Sicko`), chạy trọn bộ Quality Gates (`verify.cjs check --verify ...`) xanh hoàn toàn và xuất `fix-report.md` + `state.md`.

> 🛑 **CHỐT CHẶN BƯỚC 4 (MANDATORY HARD STOP):** Lượt này **CHỈ VÁ LỖI ACTIVE WAVE + VIẾT REGRESSION TESTS + XUẤT `fix-report.md` + `state.md`**. Tuyệt đối không tự sửa các lỗi ngoài Active Wave, không `git commit` / `git push`, không tự chạy sang Bước 5 (`05-verify.md`). Xong và đồng bộ `AUDIT_BOARD.md` là **DỪNG NGAY LẬP TỨC**!

---

## Quy trình Thực thi Bắt buộc

1. **Nạp Đầu Vào Gọn (Tránh Đọc Toàn Bộ `audit-report.md` Dư Thừa)**:
   - Đọc `.ai-workflow/audit/prompts/00-audit-rules.md`, `AGENTS.md`, `.ai-workflow/MEMORY.md`.
   - Đọc `.ai-workflow/audit/runs/<AUDIT_ID>/state.md`, `fix-plan.md` (và `final-audit.md` nếu là vòng fix lại từ Bước 5).
   - Từ `audit-report.md`, chỉ đọc đúng các khối `### [Axx-yy]` nằm trong `Active Wave` của `fix-plan.md`.
   - Đọc trực tiếp các **Canonical Repo Examples** ghi tại mục 2.3 của `fix-plan.md`.
   - **Kiểm tra Cầu chì `Strikes`**: Nếu `Strikes` trong `state.md` đã `>= 2` trên cùng lỗi chưa giải quyết được ➔ dừng sửa mù, đặt `Status: Blocked`, chạy `node .ai-workflow/scripts/verify.cjs audit-board` và trình bày rõ 2 hướng xử lý cho Human quyết định.

2. **Chu Trình Vá Gốc & Regression TDD (`systematic-debugging` + `test-driven-development`)**:
   - Với từng mã lỗi trong `Active Wave`:
     1. **Tái hiện lỗi (`Red`)**: Viết hoặc siết chặt bài test làm lộ rõ bug trước khi chạm code sản xuất.
        - Backend integration test: chạy trên Testcontainers thật (`AbstractIntegrationTest`), **cấm** mock `VectorStore`, `JdbcTemplate`, `StringRedisTemplate`, `S3Client`, hay Bucket4j `ProxyManager`.
        - Frontend: Vitest (`frontend/src/__tests__/`) hoặc Playwright **`--headed`** (`frontend/e2e/`).
        - Ops/CLI scripts: `node --test` (`scripts/demo-scripts.test.mjs`, `.ai-workflow/scripts/verify.test.cjs`).
     2. **Vá tận gốc (`Green` + `ponytail` + `Comment-Sicko`)**:
        - Sửa đúng gốc nguyên nhân với phạm vi tối thiểu; tái sử dụng policy/helper sẵn có của repo; xóa sạch dead code, AI comment tường thuật, `System.out`, `printStackTrace()`, `console.log`, `debugger`.
        - Không tự ý thêm Flyway migration (`V<N>__*.sql`) hoặc dependency mới nếu chưa được Human duyệt trong `fix-plan.md` (gặp trường hợp bắt buộc ➔ dừng hỏi Human).
        - Đồng bộ `application*.yml` / `.env.example` / `OpenApiConfig` / `docs/` nếu bản vá chạm cấu hình hay contract (giữ `dev-caller-fallback.enabled: false` và cổng né `flintflow-*`).
     3. *(Nếu `fix-plan.md` chọn `Execution Mode: Specialist Split: BE + FE`)*: Có thể ủy quyền phần độc lập qua `invoke_subagent` (`TypeName: "self"`, tách `backend/**` và `frontend/**`), sau đó tự tích hợp và chạy kiểm chứng tổng thể.

3. **Chạy Kiểm Chứng Toàn Bộ Quality Gates (`verify.cjs`)**:
   ```powershell
   # Chạy targeted tests trong lúc TDD:
   node .ai-workflow/scripts/verify.cjs check --test=<TenClassTest1>,<TenClassTest2>

   # Chạy chốt trọn bộ gates liên quan tới Active Wave:
   node .ai-workflow/scripts/verify.cjs check --verify --frontend --scripts
   ```
   *(Linh hoạt bỏ `--frontend` / `--scripts` nếu Wave chỉ chạm thuần một tầng theo `fix-plan.md`; nếu chạm luồng Playwright E2E, bắt buộc thêm `--e2e <spec>` để chạy ở chế độ **`--headed`**).*
   - **Cầu chì 2-Strike**: Nếu cùng một bản vá hoặc bài test thất bại 2 lần liên tiếp theo cùng một cách: tăng `Strikes: 2`, đặt `Status: Blocked` trong `state.md`, chạy `node .ai-workflow/scripts/verify.cjs audit-board` và dừng báo Human ngay.

4. **Ghi `fix-report.md`, Cập nhật `state.md` & Đồng bộ `AUDIT_BOARD.md`**:
   - Lưu báo cáo vào `.ai-workflow/audit/runs/<AUDIT_ID>/fix-report.md` *(nếu là Wave mới hoặc vòng sửa bổ sung từ Bước 5, nối rõ mục `## Wave <k>` / `Vòng Fix 2` để giữ trọn lịch sử tại một file)*.
   - Cập nhật `.ai-workflow/audit/runs/<AUDIT_ID>/state.md`: `Status: Ready for Review`, `Step: 04-fix`, liệt kê đầy đủ `Changed Files` (cả file mới `??`), `Open Findings: none` *(cho Active Wave)*, `Next Gate: Run 05-verify.md (New Chat + Cross-Model)`.
   - Chạy `node .ai-workflow/scripts/verify.cjs audit-board`.

---

## Định dạng Báo cáo Bắt buộc (`fix-report.md`)

```markdown
# Audit Fix Report: <AUDIT_ID> — Wave <k>

- **Branch**: `<bugfix/audit-...>`
- **Active Wave**: `Wave <k>/<total>`

## 1. Bảng Xử Lý Findings

| Mã Lỗi | Mức độ | Nguyên nhân gốc (`Root Cause`) | Thay đổi thực tế (`file:line`) | Regression Test chứng minh | Trạng thái |
|---|---|---|---|---|---|

## 2. Ghi chú Kỹ thuật & Điểm lệch Plan (Nếu có)

- **Deviations**: `None` *(hoặc nêu lý do tối đa 2 dòng/mục)*

## 3. Kết quả `verify.cjs check --verify` (Đã chạy thực tế)

*(Dán bảng `Quality Gates Summary` từ đầu ra thực tế).*
```

---

## 🛑 Hộp Câu Lệnh Chuyển Tiếp Bắt Buộc (In ở cuối câu trả lời)

```markdown
---

### ⏩ Bước tiếp theo: Tái Thẩm Định Chéo Model (Bước 5 — `Final Checker` + `OPS`)

- **🤖 Model khuyến nghị trên Antigravity (BẮT BUỘC đảo họ Model đối lập với Bước 4)**:
  - Nếu Bước 4 vừa sửa bằng **Claude** ➔ Đổi sang **Gemini 4 Carbon (High)** _(chắc chắn về Vector RBAC, Redis cache, Virtual Threads & resource locks)_.
  - Nếu Bước 4 vừa sửa bằng **Gemini** (`Orchestrator` / `Argon` / `Carbon`) ➔ Đổi sang **Claude Opus 5.5 (High)** _(đối trọng bắt lỗi biên, test giả và contract drift)_.
- **💡 Vệ sinh ngữ cảnh (Bắt buộc khuyến nghị)**: Hãy mở một **New Chat sạch** để `Final Checker` kiểm chứng hoàn toàn độc lập với thiên kiến của người viết bản vá.

Copy câu lệnh dưới đây và gửi vào ô chat:

> `Thực hiện Bước 5 (Cross-Model Re-Audit & Final Gate) cho đợt <AUDIT_ID> (Wave <k>) theo .ai-workflow/audit/prompts/05-verify.md.`
```

---

## Hard Rules

- Chỉ sửa lỗi thuộc `Active Wave`; không mở rộng phạm vi tự phát.
- Giữ toàn bộ thay đổi ở working tree (không `git commit`, không `git push`, không tự tạo `final-audit.md`).
- In xong hộp chuyển tiếp: **DỪNG LƯỢT NGAY (END TURN)**.
