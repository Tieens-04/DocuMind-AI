import assert from 'node:assert/strict';
import http from 'node:http';
import { createRequire } from 'node:module';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import {
  assertWarmupTurnResult,
  findExistingDocument,
  selectExistingMatch,
  streamChat,
  uploadDocument,
} from './seed-demo.mjs';
import { checkOllamaModel, waitForUrl } from './start-demo.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..');

async function withServer(handler, run) {
  const sockets = new Set();
  const server = http.createServer(handler);
  server.on('connection', (socket) => {
    sockets.add(socket);
    socket.on('close', () => sockets.delete(socket));
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;
  try {
    return await run(baseUrl);
  } finally {
    for (const socket of sockets) {
      socket.destroy();
    }
    await new Promise((resolve) => server.close(resolve));
  }
}

test('R1-02: findExistingDocument queries q & departmentId across pages and prioritizes COMPLETED', async () => {
  const doc = {
    filename: 'vn-hr-handbook-2026.pdf',
    mimeType: 'application/pdf',
    departmentId: '22222222-2222-2222-2222-222222222222',
    departmentCode: 'HR',
    accessLevel: 'DEPARTMENT',
  };
  const requestedUrls = [];

  await withServer(
    (req, res) => {
      requestedUrls.push(req.url);
      const url = new URL(req.url, 'http://127.0.0.1');
      const page = Number(url.searchParams.get('page') || '0');
      res.writeHead(200, { 'Content-Type': 'application/json' });
      if (page === 0) {
        res.end(
          JSON.stringify({
            items: [
              {
                id: 'noise-1',
                originalName: 'vn-hr-handbook-2026-draft.pdf',
                departmentId: doc.departmentId,
                status: 'COMPLETED',
              },
            ],
            page: 0,
            size: 100,
            totalElements: 2,
            totalPages: 2,
          }),
        );
        return;
      }
      res.end(
        JSON.stringify({
          items: [
            {
              id: 'failed-1',
              originalName: doc.filename,
              departmentId: doc.departmentId,
              status: 'FAILED',
            },
            {
              id: 'completed-1',
              originalName: doc.filename,
              departmentId: doc.departmentId,
              status: 'COMPLETED',
              chunkCount: 12,
            },
          ],
          page: 1,
          size: 100,
          totalElements: 3,
          totalPages: 2,
        }),
      );
    },
    async (baseUrl) => {
      const found = await findExistingDocument(baseUrl, 'jwt-token', doc);
      assert.equal(found?.id, 'completed-1');
      assert.equal(found?.status, 'COMPLETED');
      assert.equal(requestedUrls.length, 2);
      const firstUrl = new URL(requestedUrls[0], 'http://127.0.0.1');
      assert.equal(firstUrl.searchParams.get('q'), doc.filename);
      assert.equal(firstUrl.searchParams.get('departmentId'), doc.departmentId);
      assert.equal(firstUrl.searchParams.get('size'), '100');
    },
  );
});

test('R1-02: selectExistingMatch prefers COMPLETED > PENDING/PROCESSING > FAILED', () => {
  const doc = { filename: 'policy.pdf', departmentId: 'dept-1' };
  const chosen = selectExistingMatch(
    [
      { id: 'f1', originalName: 'policy.pdf', departmentId: 'dept-1', status: 'FAILED' },
      { id: 'p1', originalName: 'policy.pdf', departmentId: 'dept-1', status: 'PROCESSING' },
      { id: 'c1', originalName: 'policy.pdf', departmentId: 'dept-1', status: 'COMPLETED' },
    ],
    doc,
  );
  assert.equal(chosen?.id, 'c1');

  const pendingChosen = selectExistingMatch(
    [
      { id: 'f1', originalName: 'policy.pdf', departmentId: 'dept-1', status: 'FAILED' },
      { id: 'p1', originalName: 'policy.pdf', departmentId: 'dept-1', status: 'PENDING' },
    ],
    doc,
  );
  assert.equal(pendingChosen?.id, 'p1');
});

test('R1-02: uploadDocument handles HTTP 409 as SKIP for COMPLETED and actionable error for FAILED/conflict', async () => {
  const doc = {
    filename: 'vn-hr-handbook-2026.pdf',
    mimeType: 'application/pdf',
    departmentId: '22222222-2222-2222-2222-222222222222',
    departmentCode: 'HR',
    accessLevel: 'DEPARTMENT',
  };

  let existingStatus = 'COMPLETED';
  await withServer(
    (req, res) => {
      if (req.method === 'POST' && req.url.startsWith('/api/v1/documents/upload')) {
        res.writeHead(409, { 'Content-Type': 'application/problem+json' });
        res.end(JSON.stringify({ detail: 'Duplicate hash' }));
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          items: [
            {
              id: 'existing-doc-id',
              originalName: doc.filename,
              departmentId: doc.departmentId,
              status: existingStatus,
              chunkCount: 8,
            },
          ],
          page: 0,
          size: 100,
          totalElements: 1,
          totalPages: 1,
        }),
      );
    },
    async (baseUrl) => {
      const skipResult = await uploadDocument(baseUrl, 'jwt-token', doc, Buffer.from('%PDF-1.4'));
      assert.equal(skipResult.conflictAction, 'SKIP');
      assert.equal(skipResult.document.id, 'existing-doc-id');

      existingStatus = 'FAILED';
      await assert.rejects(
        () => uploadDocument(baseUrl, 'jwt-token', doc, Buffer.from('%PDF-1.4')),
        /HTTP 409.*--clean/,
      );
    },
  );
});

test('R1-03: streamChat, checkOllamaModel, and waitForUrl abort stalled connections with timeout', async () => {
  await withServer(
    (req, res) => {
      if (req.url === '/api/v1/chat/stream') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('event: token\ndata: {"delta":"partial"}\n\n');
        return; // Intentionally leave SSE stream stalled after headers + partial frame.
      }
      // Intentionally hang /api/tags and /actuator/health sockets without sending headers.
    },
    async (baseUrl) => {
      await assert.rejects(
        () => streamChat(baseUrl, 'jwt-token', 'question?', 150),
        (err) => err.name === 'TimeoutError' || err.name === 'AbortError',
      );
      await assert.rejects(
        () => checkOllamaModel(baseUrl, 'bge-m3', 150),
        /Ollama is unreachable/,
      );
      await assert.rejects(
        () => waitForUrl(`${baseUrl}/actuator/health`, 'Backend API', null, 250, 100, 30),
        /Timed out waiting for Backend API/,
      );
    },
  );
});

test('R1-04: assertWarmupTurnResult enforces citations, cacheHit, and refusal checks', () => {
  const groundedTurn = {
    label: 'HR Grounded',
    expectAbstained: false,
    expectMinCitations: 1,
    expectCacheHit: null,
  };
  assert.throws(
    () =>
      assertWarmupTurnResult(
        groundedTurn,
        { citations: [], done: { abstained: false, cacheHit: false } },
        1,
      ),
    /at least 1 citation/,
  );

  const cacheHitTurn = {
    label: 'HR L1 Cache Hit',
    expectAbstained: false,
    expectMinCitations: 1,
    expectCacheHit: true,
  };
  assert.throws(
    () =>
      assertWarmupTurnResult(
        cacheHitTurn,
        { citations: [{ fileName: 'hr.pdf' }], done: { abstained: false, cacheHit: false } },
        2,
      ),
    /expected cacheHit=true/,
  );

  const refusalTurn = {
    label: 'Sales Refusal',
    expectAbstained: true,
    expectMinCitations: 0,
    expectCacheHit: null,
  };
  assert.throws(
    () =>
      assertWarmupTurnResult(
        refusalTurn,
        { citations: [{ fileName: 'leak.pdf' }], done: { abstained: true, cacheHit: false } },
        4,
      ),
    /expected 0 citations on refusal/,
  );

  assert.doesNotThrow(() =>
    assertWarmupTurnResult(
      cacheHitTurn,
      { citations: [{ fileName: 'hr.pdf' }], done: { abstained: false, cacheHit: true } },
      2,
    ),
  );
});

test('R1-08: @playwright/test direct import exposes chromium launcher', () => {
  const requireFromFrontend = createRequire(path.join(REPO_ROOT, 'frontend', 'package.json'));
  const pw = requireFromFrontend('@playwright/test');
  assert.equal(typeof pw.chromium?.launch, 'function');
});
