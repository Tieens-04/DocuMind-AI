import { mkdir, stat } from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..');

const requireFromFrontend = createRequire(path.join(REPO_ROOT, 'frontend', 'package.json'));
const { chromium } = requireFromFrontend('@playwright/test');

const BASE_URL = (process.env.PLAYWRIGHT_BASE_URL || 'http://localhost:3002').replace(/\/+$/, '');
const DEMO_PASSWORD = 'DocuMind@2026!';
const SCREENSHOTS_DIR = path.join(REPO_ROOT, 'docs', 'screenshots');

const HR_QUESTION =
  'Nhân viên chính thức làm đủ 12 tháng được hưởng bao nhiêu ngày phép nguyên lương mỗi năm?';

async function loginViaUi(page, email, password) {
  await page.goto(`${BASE_URL}/login`, { waitUntil: 'networkidle' });
  await page.getByLabel('Email doanh nghiệp').fill(email);
  await page.getByLabel('Mật khẩu', { exact: true }).fill(password);
  await page.getByRole('button', { name: 'Đăng nhập' }).click();
  await page.waitForURL(/\/chat(?:\?|$)/, { timeout: 20_000 });
  await page.locator('#chat-question-input').waitFor({ state: 'visible', timeout: 20_000 });
}

async function logoutViaUi(page) {
  const logoutBtn = page.getByRole('button', { name: 'Đăng xuất' }).first();
  await logoutBtn.waitFor({ state: 'visible', timeout: 10_000 });
  await logoutBtn.click();
  await page.waitForURL(/\/login(?:\?|$)/, { timeout: 15_000 });
}

async function captureAndVerify(page, filename) {
  const outPath = path.join(SCREENSHOTS_DIR, filename);
  await page.screenshot({ path: outPath, fullPage: false });
  const info = await stat(outPath);
  if (info.size < 8_000) {
    throw new Error(`Captured screenshot ${filename} is unexpectedly small (${info.size} bytes)`);
  }
  console.log(`[SCREENSHOT] ${filename} (${Math.round(info.size / 1024)} KB)`);
}

async function main() {
  await mkdir(SCREENSHOTS_DIR, { recursive: true });

  // Headed mode is mandatory per project Playwright rules so execution stays visible on screen.
  const browser = await chromium.launch({ headless: false });
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await context.newPage();

  try {
    await page.goto(`${BASE_URL}/login`, { waitUntil: 'networkidle' });
    await page.getByLabel('Email doanh nghiệp').waitFor({ state: 'visible', timeout: 15_000 });
    await page.waitForTimeout(400);
    await captureAndVerify(page, '01-login-demo-accounts.png');

    await loginViaUi(page, 'manager.hr@documind.ai', DEMO_PASSWORD);
    const messageItems = page.locator('main ol.max-w-4xl > li');
    const prevCount = await messageItems.count();
    await page.locator('#chat-question-input').fill(HR_QUESTION);
    const sendBtn = page.getByRole('button', { name: 'Gửi', exact: true });
    await sendBtn.click();

    await page.waitForFunction(
      (expected) => document.querySelectorAll('main ol.max-w-4xl > li').length >= expected,
      prevCount + 2,
      { timeout: 25_000 },
    );
    await sendBtn.waitFor({ state: 'visible', timeout: 90_000 });
    await page.getByRole('progressbar').waitFor({ state: 'detached', timeout: 90_000 }).catch(() => {});

    const lastAssistant = messageItems.last();
    const citationBtn = lastAssistant.getByRole('button', {
      name: /Nguồn 1:.*vn-hr-handbook-2026\.pdf/,
    });
    await citationBtn.waitFor({ state: 'visible', timeout: 20_000 });
    await citationBtn.click();

    const previewLink = page.getByRole('link', { name: /Mở tài liệu gốc/i });
    await previewLink.waitFor({ state: 'visible', timeout: 15_000 });
    await page.locator('[data-sonner-toast]').waitFor({ state: 'detached', timeout: 5_000 }).catch(() => {});
    await page.waitForTimeout(400);
    await captureAndVerify(page, '02-chat-sse-citation-pdf-preview.png');

    await page.getByRole('button', { name: 'Đóng ngăn trích dẫn nguồn' }).click();
    await logoutViaUi(page);

    await loginViaUi(page, 'admin@documind.ai', DEMO_PASSWORD);
    await page.getByRole('link', { name: 'Kho tài liệu' }).click();
    await page.waitForURL(/\/documents$/, { timeout: 15_000 });
    await page.locator('table tbody tr', { hasText: 'vn-hr-handbook-2026.pdf' }).waitFor({
      state: 'visible',
      timeout: 20_000,
    });
    await page.locator('table tbody tr', { hasText: 'vn-it-asset-procurement-policy.pdf' }).waitFor({
      state: 'visible',
      timeout: 20_000,
    });
    await page.waitForTimeout(500);
    await captureAndVerify(page, '03-documents-rbac-vault.png');

    await page.getByRole('link', { name: 'FinOps & Audit' }).click();
    await page.waitForURL(/\/admin\/analytics$/, { timeout: 15_000 });
    const totalQueriesValue = page.getByTestId('kpi-total-queries').locator('.text-2xl');
    await totalQueriesValue.waitFor({ state: 'visible', timeout: 15_000 });
    await page.waitForFunction(
      () => {
        const el = document.querySelector('[data-testid="kpi-total-queries"] .text-2xl');
        return Boolean(el && el.textContent && el.textContent.trim() !== '0' && el.textContent.trim() !== '—');
      },
      null,
      { timeout: 15_000 },
    );
    await page.locator('table tbody tr').first().waitFor({ state: 'visible', timeout: 15_000 });
    await page.waitForTimeout(900);
    await captureAndVerify(page, '04-admin-finops-dashboard.png');
  } finally {
    await context.close();
    await browser.close();
  }
}

main().catch((error) => {
  console.error(`[ERROR] ${error.message}`);
  process.exit(1);
});
