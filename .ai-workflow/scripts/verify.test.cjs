const assert = require('node:assert/strict');
const { mkdtemp, mkdir, rm, writeFile, readFile } = require('node:fs/promises');
const { tmpdir } = require('node:os');
const path = require('node:path');
const { test } = require('node:test');

const {
  CANONICAL_STATUSES,
  validateBranchName,
  parseGitStatusPorcelain,
  classifyScopes,
  scanCleanliness,
  extractHostPortsFromCompose,
  checkSecurityBaselines,
  scanRepositoryAudit,
  parseStateMarkdown,
  parseAuditStateMarkdown,
  inferTicketState,
  inferAuditState,
  renderBoardMarkdown,
  renderAuditBoardMarkdown,
  buildBoardFromDisk,
  buildAuditBoardFromDisk,
  buildWinCmdCommand,
  extractMavenSummary,
  resolveFrontendCheckScripts,
} = require('./verify.cjs');

test('validateBranchName enforces DocuMind DA-* branch conventions and rejects codex/ or feature/', () => {
  assert.deepEqual(validateBranchName('feat/da-19-redis-rbac-cache'), {
    ok: true,
    reason: null,
  });
  assert.deepEqual(validateBranchName('bugfix/da-14-vector-filter'), {
    ok: true,
    reason: null,
  });
  assert.deepEqual(validateBranchName('chore/da-18-week2-rbac-sse-suite'), {
    ok: true,
    reason: null,
  });
  assert.deepEqual(validateBranchName('docs/da-25-architecture-guide'), {
    ok: true,
    reason: null,
  });

  for (const invalid of [
    'codex/da-18-fix',
    'feature/da-18-fix',
    'feat/DA-18-uppercase',
    'feat/cwb-18-wrong-project',
    'main',
    'master',
    '',
  ]) {
    const res = validateBranchName(invalid);
    assert.equal(res.ok, false, `expected "${invalid}" to be rejected`);
    assert.ok(res.reason && res.reason.length > 0);
  }
});

test('parseGitStatusPorcelain and classifyScopes handle modified, renamed, deleted, and untracked ?? files', () => {
  const sample = [
    ' M backend/src/main/java/com/documind/service/rag/RagChatService.java',
    'A  backend/src/main/resources/db/migration/V8__add_cache_metrics.sql',
    'D  frontend/src/components/OldBadge.tsx',
    'R  docs/old.md -> docs/new.md',
    '?? backend/src/test/java/com/documind/integration/Week2CrossGateRbacIntegrationTest.java',
    '?? frontend/e2e/chat.spec.ts',
    '?? eval/golden-dataset.json',
    '?? .ai-workflow/tasks/DA-18/state.md',
  ].join('\n');

  const parsed = parseGitStatusPorcelain(sample);
  assert.deepEqual(parsed.modified, [
    'backend/src/main/java/com/documind/service/rag/RagChatService.java',
    'backend/src/main/resources/db/migration/V8__add_cache_metrics.sql',
    'docs/new.md',
  ]);
  assert.deepEqual(parsed.deleted, ['frontend/src/components/OldBadge.tsx']);
  assert.deepEqual(parsed.untracked, [
    'backend/src/test/java/com/documind/integration/Week2CrossGateRbacIntegrationTest.java',
    'frontend/e2e/chat.spec.ts',
    'eval/golden-dataset.json',
  ]);

  const scopes = classifyScopes(parsed.liveFiles, parsed.deleted);
  assert.equal(scopes.touchesBackend, true);
  assert.equal(scopes.touchesFlyway, true);
  assert.equal(scopes.touchesFrontend, true);
  assert.equal(scopes.touchesE2E, true);
  assert.equal(scopes.touchesEval, true);
  assert.equal(scopes.touchesDocs, true);
});

test('scanCleanliness catches junk files, System.out, printStackTrace, bare @Disabled, console.log, and secrets', () => {
  const dirty = scanCleanliness({
    liveFiles: [
      '.env.local',
      'backend-error.log',
      'backend/src/main/java/com/documind/service/rag/RagChatService.java',
      'backend/src/test/java/com/documind/service/rag/RagChatServiceTest.java',
      'frontend/src/app/chat/page.tsx',
    ],
    addedLinesByFile: new Map([
      [
        'backend/src/main/java/com/documind/service/rag/RagChatService.java',
        [
          { line: 42, text: '    System.out.println("debug chunk");' },
          { line: 43, text: '    e.printStackTrace();' },
        ],
      ],
      [
        'backend/src/test/java/com/documind/service/rag/RagChatServiceTest.java',
        [{ line: 12, text: '  @Disabled' }],
      ],
      [
        'frontend/src/app/chat/page.tsx',
        [
          { line: 8, text: 'console.log("stream chunk");' },
          { line: 9, text: 'const leak = "gsk_1234567890abcdefghijklmnopqrstuvwxyz";' },
        ],
      ],
    ]),
  });

  assert.equal(dirty.ok, false);
  assert.ok(dirty.issues.some((msg) => msg.includes('.env.local')));
  assert.ok(dirty.issues.some((msg) => msg.includes('backend-error.log')));
  assert.ok(dirty.issues.some((msg) => msg.includes('System.out/err')));
  assert.ok(dirty.issues.some((msg) => msg.includes('printStackTrace')));
  assert.ok(dirty.issues.some((msg) => msg.includes('@Disabled')));
  assert.ok(dirty.issues.some((msg) => msg.includes('console.log')));
  assert.ok(dirty.issues.some((msg) => msg.includes('Groq API key')));

  const clean = scanCleanliness({
    liveFiles: [
      '.env.example',
      'backend/src/test/java/com/documind/service/rag/RagChatServiceTest.java',
    ],
    addedLinesByFile: new Map([
      [
        'backend/src/test/java/com/documind/service/rag/RagChatServiceTest.java',
        [{ line: 15, text: '  @Disabled("Requires live Ollama smoke host")' }],
      ],
    ]),
  });

  assert.deepEqual(clean, { ok: true, issues: [] });
});

test('parseStateMarkdown, inferTicketState, and extractMavenSummary work for DA-* tickets', () => {
  assert.deepEqual(CANONICAL_STATUSES, ['Todo', 'Working', 'Blocked', 'Ready for Review', 'Done']);

  const parsed = parseStateMarkdown(
    [
      '# Handoff State: DA-18',
      '- **Status**: Ready for Review',
      '- **Step**: 02-implement',
      '- **Branch**: `chore/da-18-week2-rbac-sse-suite`',
      '- **Objective**: Milestone 2 RBAC & SSE concurrency suite',
      '- **Strikes**: 0',
      '- **Next Gate**: Run 03-review.md',
    ].join('\n'),
  );
  assert.equal(parsed.status, 'Ready for Review');
  assert.equal(parsed.step, '02-implement');
  assert.equal(parsed.branch, 'chore/da-18-week2-rbac-sse-suite');
  assert.equal(parsed.strikes, 0);

  const legacyImpl = inferTicketState({
    ticketId: 'DA-18',
    files: ['jira.md', 'plan.md', 'implementation-report.md'],
    stateContent: null,
    mergedTickets: new Set(['DA-17']),
    currentBranch: 'chore/da-18-week2-rbac-sse-suite',
  });
  assert.equal(legacyImpl.status, 'Ready for Review');
  assert.match(legacyImpl.nextGate, /03-review/i);

  const merged = inferTicketState({
    ticketId: 'DA-17',
    files: ['jira.md', 'plan.md', 'precommit.md'],
    stateContent: null,
    mergedTickets: new Set(['DA-17']),
    currentBranch: 'main',
  });
  assert.equal(merged.status, 'Done');

  const summary = extractMavenSummary(
    '[INFO] Tests run: 444, Failures: 0, Errors: 0, Skipped: 10\n[INFO] All coverage checks have been met.\n[INFO] BUILD SUCCESS',
    '42.5',
  );
  assert.match(summary, /42\.5s/);
  assert.match(summary, /Tests run: 444/);
  assert.match(summary, /JaCoCo >= 75% PASS/);
});

test('buildBoardFromDisk writes deterministic BOARD.md with Blocked tickets surfaced first', async (t) => {
  const tempRoot = await mkdtemp(path.join(tmpdir(), 'documind-board-test-'));
  t.after(() => rm(tempRoot, { recursive: true, force: true }));

  const tasksDir = path.join(tempRoot, '.ai-workflow', 'tasks');
  await mkdir(path.join(tasksDir, 'DA-18'), { recursive: true });
  await mkdir(path.join(tasksDir, 'DA-17'), { recursive: true });
  await mkdir(path.join(tasksDir, 'DA-19'), { recursive: true });

  await writeFile(
    path.join(tasksDir, 'DA-18', 'plan.md'),
    '# Implementation Plan: DA-18 — Milestone 2 RBAC & SSE Suite\n',
  );
  await writeFile(path.join(tasksDir, 'DA-18', 'implementation-report.md'), '# Report\n');
  await writeFile(path.join(tasksDir, 'DA-17', 'precommit.md'), '**`SAFE TO COMMIT`**\n');
  await writeFile(
    path.join(tasksDir, 'DA-19', 'state.md'),
    [
      '# Handoff State: DA-19',
      '- **Status**: Blocked',
      '- **Step**: 04-fix',
      '- **Branch**: `feat/da-19-redis-cache`',
      '- **Objective**: RBAC-scoped L1/L2 cache',
      '- **Strikes**: 2',
      '- **Next Gate**: Human decision on scope_version invalidation',
    ].join('\n'),
  );

  const boardPath = path.join(tempRoot, '.ai-workflow', 'BOARD.md');
  const result = await buildBoardFromDisk({
    repoRoot: tempRoot,
    mergedTickets: new Set(['DA-17']),
    currentBranch: 'chore/da-18-week2-rbac-sse-suite',
    writeToDisk: true,
  });

  assert.equal(result.active.length, 2);
  assert.equal(result.active[0].ticketId, 'DA-19');
  assert.equal(result.active[1].ticketId, 'DA-18');
  assert.equal(result.done.length, 1);
  assert.equal(result.done[0].ticketId, 'DA-17');

  const written = await readFile(boardPath, 'utf8');
  assert.equal(written, renderBoardMarkdown(result));
});

test('buildWinCmdCommand preserves -Dtest=ClassA,ClassB quoting for cmd.exe /d /s /c', () => {
  const cmd = buildWinCmdCommand('mvnw.cmd', [
    'test',
    '-Dtest=Week2CrossGateRbacIntegrationTest,Week2SseConcurrencyAndResilienceIntegrationTest',
  ]);
  assert.equal(
    cmd,
    '"mvnw.cmd test "-Dtest=Week2CrossGateRbacIntegrationTest,Week2SseConcurrencyAndResilienceIntegrationTest""',
  );
});

test('validateBranchName accepts audit-* branches and rejects forbidden audit prefixes', () => {
  for (const valid of [
    'bugfix/audit-01-rbac-hardening',
    'chore/audit-02-cleanup',
    'audit/audit-03-full-sweep',
    'docs/audit-04-report',
  ]) {
    assert.deepEqual(validateBranchName(valid), { ok: true, reason: null });
  }

  for (const invalid of [
    'feat/audit-01-bad',
    'codex/audit-01-bad',
    'feature/audit-01-bad',
    'bugfix/AUDIT-01-upper',
  ]) {
    const res = validateBranchName(invalid);
    assert.equal(res.ok, false, `expected "${invalid}" to be rejected`);
  }
});

test('classifyScopes detects touchesScripts for scripts/ changes', () => {
  const parsed = parseGitStatusPorcelain(' M scripts/seed-demo.mjs\n?? scripts/new-check.mjs\n');
  const scopes = classifyScopes(parsed.liveFiles, parsed.deleted);
  assert.equal(scopes.touchesScripts, true);
  assert.equal(scopes.touchesBackend, false);
});

test('checkSecurityBaselines distinguishes host vs container ports and flags unsafe config', async (t) => {
  const tempRoot = await mkdtemp(path.join(tmpdir(), 'documind-sec-baseline-'));
  t.after(() => rm(tempRoot, { recursive: true, force: true }));

  await mkdir(path.join(tempRoot, 'backend', 'src', 'main', 'resources'), { recursive: true });
  await mkdir(path.join(tempRoot, 'frontend'), { recursive: true });

  await writeFile(
    path.join(tempRoot, 'backend', 'src', 'main', 'resources', 'application.yml'),
    [
      'server:',
      '  error:',
      '    include-stacktrace: never',
      'documind:',
      '  security:',
      '    dev-caller-fallback:',
      '      enabled: false',
    ].join('\n'),
  );
  await writeFile(
    path.join(tempRoot, 'backend', 'src', 'main', 'resources', 'application-prod.yml'),
    'server:\n  error:\n    include-stacktrace: never\n',
  );
  await writeFile(
    path.join(tempRoot, 'frontend', 'Dockerfile'),
    'ARG NEXT_PUBLIC_DEMO_ACCOUNTS=false\n',
  );
  await writeFile(
    path.join(tempRoot, 'docker-compose.yml'),
    [
      'services:',
      '  redis:',
      '    ports:',
      '      - "${BIND_HOST:-127.0.0.1}:${REDIS_PORT:-6380}:6379"',
      '  backend:',
      '    ports:',
      '      - "${SERVER_PORT:-8081}:8080"',
      '  frontend:',
      '    ports:',
      '      - "${FRONTEND_PORT:-3002}:3000"',
      '  minio-init:',
      '    entrypoint: ["mc anonymous set none local/documind-documents"]',
    ].join('\n'),
  );
  await writeFile(
    path.join(tempRoot, '.env.example'),
    'POSTGRES_PORT=5432\nREDIS_PORT=6380\nSERVER_PORT=8081\nFRONTEND_PORT=3002\n',
  );

  const hostPorts = extractHostPortsFromCompose(
    await readFile(path.join(tempRoot, 'docker-compose.yml'), 'utf8'),
  );
  assert.deepEqual(
    hostPorts.map((p) => p.port),
    [6380, 8081, 3002],
  );

  const safeResult = checkSecurityBaselines(tempRoot, ['.env.example', 'docker-compose.yml']);
  assert.equal(safeResult.ok, true, `unexpected issues: ${safeResult.issues.join('; ')}`);

  // Mutate into unsafe config: tracked .env, dev-caller-fallback true, demo accounts true, and FlintFlow 6379 collision
  await writeFile(
    path.join(tempRoot, 'backend', 'src', 'main', 'resources', 'application.yml'),
    [
      'server:',
      '  error:',
      '    include-stacktrace: always',
      'documind:',
      '  security:',
      '    dev-caller-fallback:',
      '      enabled: true',
    ].join('\n'),
  );
  await writeFile(
    path.join(tempRoot, 'frontend', 'Dockerfile'),
    'ARG NEXT_PUBLIC_DEMO_ACCOUNTS=true\n',
  );
  await writeFile(
    path.join(tempRoot, 'docker-compose.yml'),
    'services:\n  redis:\n    ports:\n      - "${BIND_HOST:-127.0.0.1}:${REDIS_PORT:-6379}:6379"\n',
  );

  const unsafeResult = checkSecurityBaselines(tempRoot, ['.env', 'docker-compose.yml']);
  assert.equal(unsafeResult.ok, false);
  assert.ok(unsafeResult.issues.some((m) => m.includes('.env')));
  assert.ok(unsafeResult.issues.some((m) => m.includes('dev-caller-fallback')));
  assert.ok(unsafeResult.issues.some((m) => m.includes('include-stacktrace')));
  assert.ok(unsafeResult.issues.some((m) => m.includes('NEXT_PUBLIC_DEMO_ACCOUNTS')));
  assert.ok(unsafeResult.issues.some((m) => m.includes('6379')));
});

test('scanRepositoryAudit counts inventory, finds hygiene/advisories, and skips test/example secret false positives', async (t) => {
  const tempRoot = await mkdtemp(path.join(tmpdir(), 'documind-audit-scan-'));
  t.after(() => rm(tempRoot, { recursive: true, force: true }));

  await mkdir(path.join(tempRoot, 'backend', 'src', 'main', 'java', 'com', 'documind'), {
    recursive: true,
  });
  await mkdir(path.join(tempRoot, 'backend', 'src', 'test', 'java', 'com', 'documind'), {
    recursive: true,
  });
  await mkdir(path.join(tempRoot, 'frontend', 'src', 'app'), { recursive: true });
  await mkdir(path.join(tempRoot, 'scripts'), { recursive: true });

  await writeFile(
    path.join(tempRoot, 'backend', 'src', 'main', 'java', 'com', 'documind', 'BadService.java'),
    [
      'public class BadService {',
      '  // TODO: fix leak',
      '  @SuppressWarnings("unchecked")',
      '  void run() {',
      '    try {',
      '      System.out.println("oops");',
      '    } catch (Exception e) {',
      '    }',
      '  }',
      '}',
    ].join('\n'),
  );
  await writeFile(
    path.join(tempRoot, 'backend', 'src', 'test', 'java', 'com', 'documind', 'FixtureTest.java'),
    'class FixtureTest { String fake = "gsk_1234567890abcdefghijklmnopqrstuvwxyz"; }\n',
  );
  await writeFile(
    path.join(tempRoot, 'frontend', 'src', 'app', 'page.tsx'),
    'export function Page() { const x = {} as any; console.log(x); return null; }\n',
  );
  await writeFile(path.join(tempRoot, 'scripts', 'helper.mjs'), 'export const ok = true;\n');

  const trackedFiles = [
    'backend/src/main/java/com/documind/BadService.java',
    'backend/src/test/java/com/documind/FixtureTest.java',
    'frontend/src/app/page.tsx',
    'scripts/helper.mjs',
  ];

  const res = scanRepositoryAudit({ repoRoot: tempRoot, trackedFiles, scope: 'all' });
  assert.equal(res.inventory.backendMain, 1);
  assert.equal(res.inventory.backendTest, 1);
  assert.equal(res.inventory.frontendSrc, 1);
  assert.equal(res.inventory.scripts, 1);
  assert.equal(res.hygiene.ok, false);
  assert.ok(res.hygiene.issues.some((m) => m.includes('System.out/err')));
  assert.ok(res.hygiene.issues.some((m) => m.includes('console.log')));
  assert.equal(
    res.hygiene.issues.some((m) => m.includes('FixtureTest.java')),
    false,
    'synthetic secrets in test fixtures must not trigger hygiene failures',
  );
  assert.equal(res.advisories.todoFixme.count, 1);
  assert.equal(res.advisories.emptyCatch.count, 1);
  assert.equal(res.advisories.suppressWarnings.count, 1);
  assert.equal(res.advisories.tsAnyOrIgnore.count, 1);
});

test('buildAuditBoardFromDisk sorts Blocked -> Ready for Review -> Working -> Done and infers legacy states', async (t) => {
  const tempRoot = await mkdtemp(path.join(tmpdir(), 'documind-audit-board-'));
  t.after(() => rm(tempRoot, { recursive: true, force: true }));

  const runsDir = path.join(tempRoot, '.ai-workflow', 'audit', 'runs');
  await mkdir(path.join(runsDir, 'AUDIT-01'), { recursive: true });
  await mkdir(path.join(runsDir, 'AUDIT-02'), { recursive: true });
  await mkdir(path.join(runsDir, 'AUDIT-03'), { recursive: true });
  await mkdir(path.join(runsDir, 'AUDIT-04'), { recursive: true });

  await writeFile(path.join(runsDir, 'AUDIT-01', 'deliver.md'), '**`DELIVERED — PR CREATED`**\n');
  await writeFile(path.join(runsDir, 'AUDIT-02', 'scope.md'), '# Scope\n');
  await writeFile(
    path.join(runsDir, 'AUDIT-03', 'audit-report.md'),
    '- **Scope**: `full` · **Tổng hợp Findings**: `Total: 4`\n',
  );
  await writeFile(
    path.join(runsDir, 'AUDIT-04', 'state.md'),
    [
      '# Audit Handoff State: AUDIT-04',
      '- **Status**: Blocked',
      '- **Step**: 04-fix',
      '- **Branch**: `bugfix/audit-04-wave1-rbac`',
      '- **Scope**: backend',
      '- **Waves**: 1/2',
      '- **Findings**: total=3, P0=1, P1=2',
      '- **Strikes**: 2',
      '- **Next Gate**: Human approval for Flyway migration',
    ].join('\n'),
  );

  const parsed = parseAuditStateMarkdown(
    await readFile(path.join(runsDir, 'AUDIT-04', 'state.md'), 'utf8'),
  );
  assert.equal(parsed.status, 'Blocked');
  assert.equal(parsed.waves, '1/2');
  assert.equal(parsed.strikes, 2);

  const fallback = inferAuditState({
    auditId: 'AUDIT-02',
    files: ['scope.md'],
    stateContent: null,
  });
  assert.equal(fallback.status, 'Working');

  const board = await buildAuditBoardFromDisk({
    repoRoot: tempRoot,
    currentBranch: 'main',
    writeToDisk: true,
  });
  assert.equal(board.active.length, 3);
  assert.equal(board.active[0].auditId, 'AUDIT-04');
  assert.equal(board.active[1].auditId, 'AUDIT-03');
  assert.equal(board.active[2].auditId, 'AUDIT-02');
  assert.equal(board.done.length, 1);
  assert.equal(board.done[0].auditId, 'AUDIT-01');

  const written = await readFile(path.join(tempRoot, '.ai-workflow', 'AUDIT_BOARD.md'), 'utf8');
  assert.equal(written, renderAuditBoardMarkdown(board));
});

test('resolveFrontendCheckScripts prefers test:coverage and falls back to test', () => {
  assert.deepEqual(
    resolveFrontendCheckScripts({
      lint: 'next lint',
      typecheck: 'tsc --noEmit',
      test: 'vitest run',
      'test:coverage': 'vitest run --coverage',
      build: 'next build',
    }),
    [
      ['Frontend Lint', 'lint'],
      ['Frontend Typecheck', 'typecheck'],
      ['Frontend Tests & Coverage', 'test:coverage'],
      ['Frontend Build', 'build'],
    ],
  );

  assert.deepEqual(
    resolveFrontendCheckScripts({
      lint: 'next lint',
      test: 'vitest run',
    }),
    [
      ['Frontend Lint', 'lint'],
      ['Frontend Tests', 'test'],
    ],
  );
});
