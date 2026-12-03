import { readFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..');

export const DEMO_PASSWORD = 'DocuMind@2026!';
export const SHORT_FETCH_TIMEOUT_MS = 10_000;
export const LONG_FETCH_TIMEOUT_MS = 120_000;

function parseArgs(argv) {
  const options = {
    apiUrl: (process.env.API_BASE_URL || 'http://localhost:8081').replace(/\/+$/, ''),
    skipChat: false,
    timeoutMs: 120_000,
  };

  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--skip-chat') {
      options.skipChat = true;
    } else if (arg === '--api-url' && argv[i + 1]) {
      options.apiUrl = argv[++i].replace(/\/+$/, '');
    } else if (arg === '--timeout-ms' && argv[i + 1]) {
      const parsed = Number.parseInt(argv[++i], 10);
      if (!Number.isFinite(parsed) || parsed <= 0) {
        throw new Error(`Invalid --timeout-ms value: ${argv[i]}`);
      }
      options.timeoutMs = parsed;
    } else {
      throw new Error(`Unknown or incomplete argument: ${arg}`);
    }
  }
  return options;
}

export async function login(apiUrl, email, password, timeoutMs = SHORT_FETCH_TIMEOUT_MS) {
  const response = await fetch(`${apiUrl}/api/v1/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, password }),
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (!response.ok) {
    const body = await response.text();
    throw new Error(`Login failed for ${email}: HTTP ${response.status} — ${body}`);
  }
  const payload = await response.json();
  if (!payload.accessToken) {
    throw new Error(`Login response for ${email} missing accessToken`);
  }
  return payload.accessToken;
}

export function selectExistingMatch(items, doc) {
  const matches = (Array.isArray(items) ? items : []).filter(
    (item) => item?.originalName === doc.filename && item?.departmentId === doc.departmentId,
  );
  if (matches.length === 0) {
    return null;
  }
  return (
    matches.find((item) => item.status === 'COMPLETED') ||
    matches.find((item) => item.status === 'PENDING' || item.status === 'PROCESSING') ||
    matches.find((item) => item.status === 'FAILED') ||
    matches[0]
  );
}

export async function findExistingDocument(apiUrl, token, doc, timeoutMs = SHORT_FETCH_TIMEOUT_MS) {
  const pageSize = 100;
  let pageIndex = 0;
  let totalPages = 1;
  const collected = [];

  while (pageIndex < totalPages) {
    const params = new URLSearchParams({
      q: doc.filename,
      departmentId: doc.departmentId,
      page: String(pageIndex),
      size: String(pageSize),
    });
    const response = await fetch(`${apiUrl}/api/v1/documents?${params.toString()}`, {
      headers: { Authorization: `Bearer ${token}` },
      signal: AbortSignal.timeout(timeoutMs),
    });
    if (!response.ok) {
      const body = await response.text();
      throw new Error(`Failed to list documents for ${doc.filename}: HTTP ${response.status} — ${body}`);
    }
    const page = await response.json();
    const items = Array.isArray(page.items) ? page.items : [];
    collected.push(...items);

    const exactCompleted = selectExistingMatch(collected, doc);
    if (exactCompleted?.status === 'COMPLETED') {
      return exactCompleted;
    }

    if (Number.isInteger(page.totalPages) && page.totalPages >= 0) {
      totalPages = page.totalPages;
    } else if (items.length < pageSize) {
      break;
    } else {
      totalPages = pageIndex + 2;
    }
    pageIndex += 1;
  }

  return selectExistingMatch(collected, doc);
}

export async function uploadDocument(
  apiUrl,
  token,
  doc,
  fileBytes,
  timeoutMs = LONG_FETCH_TIMEOUT_MS,
  lookupTimeoutMs = SHORT_FETCH_TIMEOUT_MS,
) {
  const form = new FormData();
  form.append('file', new Blob([fileBytes], { type: doc.mimeType }), doc.filename);

  const params = new URLSearchParams({
    accessLevel: doc.accessLevel,
    departmentId: doc.departmentId,
  });

  const response = await fetch(`${apiUrl}/api/v1/documents/upload?${params.toString()}`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}` },
    body: form,
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (response.status === 409) {
    const existing = await findExistingDocument(apiUrl, token, doc, lookupTimeoutMs);
    if (existing?.status === 'COMPLETED') {
      return { conflictAction: 'SKIP', document: existing };
    }
    if (existing?.status === 'PENDING' || existing?.status === 'PROCESSING') {
      return { conflictAction: 'WAIT', document: existing };
    }
    const detail = existing?.status === 'FAILED'
      ? `existing document ${existing.id} is in FAILED state`
      : 'a document with the same SHA-256 hash already exists in this department';
    throw new Error(
      `Upload conflict (HTTP 409) for ${doc.filename} in ${doc.departmentCode}: ${detail}. Delete the conflicting/FAILED document or re-run with 'start-demo --clean'.`,
    );
  }
  if (response.status !== 202) {
    const body = await response.text();
    throw new Error(`Upload failed for ${doc.filename}: HTTP ${response.status} — ${body}`);
  }
  return { conflictAction: 'UPLOADED', document: await response.json() };
}

export async function waitForDocumentCompleted(
  apiUrl,
  token,
  docId,
  filename,
  deadlineMs,
  requestTimeoutMs = SHORT_FETCH_TIMEOUT_MS,
) {
  while (Date.now() < deadlineMs) {
    const perRequestMs = Math.min(requestTimeoutMs, Math.max(50, deadlineMs - Date.now()));
    const response = await fetch(`${apiUrl}/api/v1/documents/${docId}/status`, {
      headers: { Authorization: `Bearer ${token}` },
      signal: AbortSignal.timeout(perRequestMs),
    });
    if (!response.ok) {
      const body = await response.text();
      throw new Error(`Status poll failed for ${filename} (${docId}): HTTP ${response.status} — ${body}`);
    }
    const statusPayload = await response.json();
    if (statusPayload.status === 'COMPLETED') {
      return statusPayload;
    }
    if (statusPayload.status === 'FAILED') {
      throw new Error(
        `Ingestion FAILED for ${filename} (${docId}): ${statusPayload.errorMessage || 'unknown reason'}`,
      );
    }
    await new Promise((resolve) => setTimeout(resolve, 1500));
  }
  throw new Error(`Timed out waiting for ${filename} (${docId}) to reach COMPLETED`);
}

export function parseSseFrames(buffer) {
  const events = [];
  let rest = buffer;
  while (true) {
    const splitMatch = /\r?\n\r?\n/.exec(rest);
    if (!splitMatch) break;
    const rawBlock = rest.slice(0, splitMatch.index);
    rest = rest.slice(splitMatch.index + splitMatch[0].length);
    if (!rawBlock.trim()) continue;

    let eventName = 'message';
    const dataLines = [];
    for (const line of rawBlock.split(/\r?\n/)) {
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim();
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart());
      }
    }
    if (dataLines.length > 0) {
      const rawData = dataLines.join('\n');
      try {
        events.push({ event: eventName, data: JSON.parse(rawData) });
      } catch {
        events.push({ event: eventName, data: rawData });
      }
    }
  }
  return { events, rest };
}

export async function streamChat(apiUrl, token, question, timeoutMs = LONG_FETCH_TIMEOUT_MS) {
  const response = await fetch(`${apiUrl}/api/v1/chat/stream`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      Authorization: `Bearer ${token}`,
    },
    body: JSON.stringify({ question }),
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (!response.ok || !response.body) {
    const body = await response.text();
    throw new Error(`Chat stream failed: HTTP ${response.status} — ${body}`);
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let citations = [];
  let doneEvent = null;
  let errorEvent = null;
  let answerText = '';

  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const parsed = parseSseFrames(buffer);
      buffer = parsed.rest;
      for (const frame of parsed.events) {
        if (frame.event === 'citations' && Array.isArray(frame.data?.citations)) {
          citations = frame.data.citations;
        } else if (frame.event === 'token' && typeof frame.data?.delta === 'string') {
          answerText += frame.data.delta;
        } else if (frame.event === 'done') {
          doneEvent = frame.data;
        } else if (frame.event === 'error') {
          errorEvent = frame.data;
        }
      }
    }
    buffer += decoder.decode();
    const trailing = parseSseFrames(`${buffer}\n\n`);
    for (const frame of trailing.events) {
      if (frame.event === 'citations' && Array.isArray(frame.data?.citations)) {
        citations = frame.data.citations;
      } else if (frame.event === 'done') {
        doneEvent = frame.data;
      } else if (frame.event === 'error') {
        errorEvent = frame.data;
      }
    }
  } finally {
    await reader.cancel().catch(() => {});
  }

  if (errorEvent) {
    throw new Error(`SSE error event: ${JSON.stringify(errorEvent)}`);
  }
  if (!doneEvent) {
    throw new Error('SSE stream ended without done event');
  }
  return { citations, done: doneEvent, answerText };
}

export function assertWarmupTurnResult(turn, result, turnNumber) {
  const { abstained, cacheHit } = result.done || {};
  const citationCount = Array.isArray(result.citations) ? result.citations.length : 0;

  if (abstained !== turn.expectAbstained) {
    throw new Error(
      `Warmup turn ${turnNumber} (${turn.label}) expected abstained=${turn.expectAbstained}, got ${abstained}`,
    );
  }
  if (!turn.expectAbstained) {
    const minCitations = turn.expectMinCitations ?? 1;
    if (citationCount < minCitations) {
      throw new Error(
        `Warmup turn ${turnNumber} (${turn.label}) expected at least ${minCitations} citation(s), got ${citationCount}`,
      );
    }
  } else if (citationCount !== 0) {
    throw new Error(
      `Warmup turn ${turnNumber} (${turn.label}) expected 0 citations on refusal, got ${citationCount}`,
    );
  }
  if (turn.expectCacheHit === true && cacheHit !== true) {
    throw new Error(
      `Warmup turn ${turnNumber} (${turn.label}) expected cacheHit=true, got ${cacheHit}`,
    );
  }
}

async function runWarmupChats(apiUrl, adminToken) {
  const hrToken = await login(apiUrl, 'manager.hr@documind.ai', DEMO_PASSWORD);
  const salesToken = await login(apiUrl, 'employee.sales@documind.ai', DEMO_PASSWORD);

  const turns = [
    {
      label: 'HR Manager (Grounded PDF Citation)',
      token: hrToken,
      question: 'Nhân viên chính thức làm đủ 12 tháng được hưởng bao nhiêu ngày phép nguyên lương mỗi năm?',
      expectAbstained: false,
      expectMinCitations: 1,
      expectCacheHit: null,
    },
    {
      label: 'HR Manager (Redis L1 Cache Hit)',
      token: hrToken,
      question: 'Nhân viên chính thức làm đủ 12 tháng được hưởng bao nhiêu ngày phép nguyên lương mỗi năm?',
      expectAbstained: false,
      expectMinCitations: 1,
      expectCacheHit: true,
    },
    {
      label: 'Sales Viewer (Grounded DOCX Citation)',
      token: salesToken,
      question: 'Hạn mức tiền phòng khách sạn tối đa mỗi đêm khi công tác tại Hà Nội, Đà Nẵng và TP. Hồ Chí Minh là bao nhiêu?',
      expectAbstained: false,
      expectMinCitations: 1,
      expectCacheHit: null,
    },
    {
      label: 'Sales Viewer (Cross-Dept CONFIDENTIAL Safe Refusal)',
      token: salesToken,
      question: 'What initial percentage of live production traffic and soak duration does every canary release begin with?',
      expectAbstained: true,
      expectMinCitations: 0,
      expectCacheHit: null,
    },
    {
      label: 'System Admin (IT CONFIDENTIAL PDF Citation)',
      token: adminToken,
      question: 'What initial percentage of live production traffic and soak duration does every canary release begin with?',
      expectAbstained: false,
      expectMinCitations: 1,
      expectCacheHit: null,
    },
  ];

  console.log(`\n[CHAT] Running ${turns.length}-turn multi-role SSE warmup...`);
  for (let i = 0; i < turns.length; i += 1) {
    const turn = turns[i];
    const result = await streamChat(apiUrl, turn.token, turn.question);
    assertWarmupTurnResult(turn, result, i + 1);
    const { abstained, cacheHit, cacheTier, modelProvider, latencyMs } = result.done;
    console.log(
      `  [${i + 1}/${turns.length}] ${turn.label} -> abstained=${abstained}, citations=${result.citations.length}, cacheHit=${cacheHit} (${cacheTier}), provider=${modelProvider}, latency=${latencyMs}ms`,
    );
  }
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  const manifestPath = path.join(REPO_ROOT, 'seed-demo', 'manifest.json');
  const manifest = JSON.parse(await readFile(manifestPath, 'utf8'));

  console.log(`[SEED] DocuMind AI v${manifest.version} -> ${options.apiUrl}`);
  const adminToken = await login(options.apiUrl, 'admin@documind.ai', DEMO_PASSWORD);

  const pendingPolls = [];
  let uploadedCount = 0;
  let skippedCount = 0;

  for (const doc of manifest.documents) {
    const match = await findExistingDocument(options.apiUrl, adminToken, doc);
    if (match?.status === 'COMPLETED') {
      console.log(`[SKIP] ${doc.filename} (${doc.departmentCode}/${doc.accessLevel}, chunks=${match.chunkCount})`);
      skippedCount += 1;
      continue;
    }
    if (match && (match.status === 'PENDING' || match.status === 'PROCESSING')) {
      console.log(`[WAIT] ${doc.filename} already ${match.status} (${match.id})`);
      pendingPolls.push({ id: match.id, filename: doc.filename });
      continue;
    }
    if (match?.status === 'FAILED') {
      throw new Error(
        `Document '${doc.filename}' is in FAILED state (${match.id}, ${doc.departmentCode}). Delete the failed document or re-run with 'start-demo --clean' before re-seeding.`,
      );
    }

    const fileBytes = await readFile(path.join(REPO_ROOT, 'seed-demo', 'corpus', doc.filename));
    const uploadResult = await uploadDocument(options.apiUrl, adminToken, doc, fileBytes);
    if (uploadResult.conflictAction === 'SKIP') {
      console.log(
        `[SKIP] ${doc.filename} (HTTP 409 duplicate — already COMPLETED, chunks=${uploadResult.document.chunkCount})`,
      );
      skippedCount += 1;
      continue;
    }
    if (uploadResult.conflictAction === 'WAIT') {
      console.log(`[WAIT] ${doc.filename} already ${uploadResult.document.status} (${uploadResult.document.id})`);
      pendingPolls.push({ id: uploadResult.document.id, filename: doc.filename });
      continue;
    }
    console.log(
      `[UPLOAD] ${doc.filename} -> 202 Accepted (${uploadResult.document.id}, ${doc.departmentCode}/${doc.accessLevel})`,
    );
    pendingPolls.push({ id: uploadResult.document.id, filename: doc.filename });
    uploadedCount += 1;
  }

  if (pendingPolls.length > 0) {
    const deadlineMs = Date.now() + options.timeoutMs;
    console.log(`[INGEST] Polling ${pendingPolls.length} document(s) until COMPLETED...`);
    for (const item of pendingPolls) {
      const done = await waitForDocumentCompleted(options.apiUrl, adminToken, item.id, item.filename, deadlineMs);
      console.log(`[READY] ${item.filename} -> COMPLETED (chunks=${done.chunkCount}, version=${done.currentVersion})`);
    }
  }

  if (!options.skipChat) {
    await runWarmupChats(options.apiUrl, adminToken);
  } else {
    console.log('\n[CHAT] Skipped (--skip-chat).');
  }

  console.log(
    `\n[DONE] Seed complete: ${uploadedCount} uploaded, ${skippedCount} skipped (total corpus: ${manifest.documents.length}).`,
  );
}

const isEntryPoint = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(__filename);
if (isEntryPoint) {
  main().catch((error) => {
    console.error(`[ERROR] ${error.message}`);
    process.exit(1);
  });
}
