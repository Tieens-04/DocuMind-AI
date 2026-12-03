import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { copyFile, readFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const REPO_ROOT = path.resolve(__dirname, '..');
const COMPOSE_PROJECT = 'documind-ai';
export const FETCH_TIMEOUT_MS = 10_000;
const DEMO_PASSWORD = 'DocuMind@2026!';

function parseArgs(argv) {
  const options = { clean: false, skipChat: false, noBuild: false };
  for (const arg of argv) {
    if (arg === '--clean') options.clean = true;
    else if (arg === '--skip-chat') options.skipChat = true;
    else if (arg === '--no-build') options.noBuild = true;
    else throw new Error(`Unknown option: ${arg}`);
  }
  return options;
}

function parseEnvText(content) {
  const env = {};
  for (const rawLine of content.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    const eqIdx = line.indexOf('=');
    if (eqIdx <= 0) continue;
    const key = line.slice(0, eqIdx).trim();
    let value = line.slice(eqIdx + 1).trim();
    if (
      (value.startsWith('"') && value.endsWith('"')) ||
      (value.startsWith("'") && value.endsWith("'"))
    ) {
      value = value.slice(1, -1);
    }
    env[key] = value;
  }
  return env;
}

function runCommand(cmd, args) {
  const result = spawnSync(cmd, args, { cwd: REPO_ROOT, stdio: 'inherit' });
  if (result.error) {
    throw result.error;
  }
  if (result.status !== 0) {
    throw new Error(`Command failed (${result.status}): ${cmd} ${args.join(' ')}`);
  }
}

export async function checkOllamaModel(ollamaUrl, modelName, timeoutMs = FETCH_TIMEOUT_MS) {
  const tagsUrl = `${ollamaUrl.replace(/\/+$/, '')}/api/tags`;
  let response;
  try {
    response = await fetch(tagsUrl, { signal: AbortSignal.timeout(timeoutMs) });
  } catch (error) {
    throw new Error(`Ollama is unreachable at ${tagsUrl}. Start Ollama and run 'ollama pull ${modelName}'. (${error.message})`);
  }
  if (!response.ok) {
    throw new Error(`Ollama /api/tags returned HTTP ${response.status} at ${tagsUrl}`);
  }
  const payload = await response.json();
  const models = Array.isArray(payload.models) ? payload.models : [];
  const hasModel = models.some(
    (m) => m.name === modelName || m.name === `${modelName}:latest` || m.name?.startsWith(`${modelName}:`),
  );
  if (!hasModel) {
    throw new Error(`Ollama model '${modelName}' is missing. Run: ollama pull ${modelName}`);
  }
  console.log(`[PREFLIGHT] Ollama OK (${ollamaUrl}, model=${modelName})`);
}

export async function waitForUrl(
  url,
  label,
  validateBody,
  timeoutMs = 180_000,
  requestTimeoutMs = FETCH_TIMEOUT_MS,
  pollIntervalMs = 2500,
) {
  const deadline = Date.now() + timeoutMs;
  let lastError = 'not ready';
  while (Date.now() < deadline) {
    try {
      const perRequestMs = Math.min(requestTimeoutMs, Math.max(50, deadline - Date.now()));
      const response = await fetch(url, { signal: AbortSignal.timeout(perRequestMs) });
      if (response.ok) {
        const text = await response.text();
        if (!validateBody || validateBody(text)) {
          console.log(`[HEALTH] ${label} is ready (${url})`);
          return;
        }
        lastError = `unexpected payload: ${text.slice(0, 120)}`;
      } else {
        lastError = `HTTP ${response.status}`;
      }
    } catch (error) {
      lastError = error.message;
    }
    const remaining = deadline - Date.now();
    if (remaining <= 0) break;
    await new Promise((resolve) => setTimeout(resolve, Math.min(pollIntervalMs, remaining)));
  }
  throw new Error(`Timed out waiting for ${label} at ${url} (${lastError})`);
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  const envPath = path.join(REPO_ROOT, '.env');
  const envExamplePath = path.join(REPO_ROOT, '.env.example');

  if (!existsSync(envPath)) {
    await copyFile(envExamplePath, envPath);
    console.log('[ENV] Created .env from .env.example — remember to configure GROQ_API_KEY for live LLM chat.');
  }

  const envConfig = parseEnvText(await readFile(envPath, 'utf8'));
  const manifest = JSON.parse(await readFile(path.join(REPO_ROOT, 'seed-demo', 'manifest.json'), 'utf8'));
  const serverPort = envConfig.SERVER_PORT || '8081';
  const frontendPort = envConfig.FRONTEND_PORT || '3002';
  const ollamaUrl = envConfig.OLLAMA_BASE_URL || 'http://localhost:11434';
  const ollamaModel = envConfig.OLLAMA_EMBEDDING_MODEL || 'bge-m3';
  const hasLlmKey = Boolean((envConfig.GROQ_API_KEY || '').trim() || (envConfig.GEMINI_API_KEY || '').trim());

  if (!options.skipChat && !hasLlmKey) {
    console.warn('[WARN] Neither GROQ_API_KEY nor GEMINI_API_KEY is set in .env; chat warmup may fail unless exported in environment.');
  }

  try {
    execFileSync('docker', ['info'], { cwd: REPO_ROOT, stdio: 'ignore' });
    console.log('[PREFLIGHT] Docker daemon OK');
  } catch {
    throw new Error('Docker daemon is not running. Start Docker Desktop and retry.');
  }

  await checkOllamaModel(ollamaUrl, ollamaModel);

  if (options.clean) {
    console.log(`[DOCKER] Resetting '${COMPOSE_PROJECT}' containers and volumes (--clean)...`);
    runCommand('docker', ['compose', '-p', COMPOSE_PROJECT, 'down', '-v', '--remove-orphans']);
  }

  const upArgs = ['compose', '-p', COMPOSE_PROJECT, 'up', '-d'];
  if (!options.noBuild) {
    upArgs.push('--build');
  }
  console.log(`[DOCKER] Starting stack (${upArgs.join(' ')})...`);
  runCommand('docker', upArgs);

  const apiBaseUrl = `http://localhost:${serverPort}`;
  const frontendBaseUrl = `http://localhost:${frontendPort}`;

  await waitForUrl(
    `${apiBaseUrl}/actuator/health`,
    'Backend API',
    (body) => JSON.parse(body).status === 'UP',
  );
  await waitForUrl(`${frontendBaseUrl}/login`, 'Frontend UI');

  const seedArgs = [path.join(__dirname, 'seed-demo.mjs'), '--api-url', apiBaseUrl];
  if (options.skipChat) {
    seedArgs.push('--skip-chat');
  }
  runCommand(process.execPath, seedArgs);

  console.log(`\n=== DocuMind AI v${manifest.version} Demo Ready ===`);
  console.log(`Frontend UI   : ${frontendBaseUrl}/login`);
  console.log(`Swagger UI    : ${apiBaseUrl}/swagger-ui.html`);
  console.log(`MinIO Console : http://localhost:${envConfig.MINIO_CONSOLE_PORT || '9001'}`);
  console.log(`Demo Accounts (password: ${DEMO_PASSWORD}):`);
  console.log('  - admin@documind.ai          (SYSTEM_ADMIN / IT)');
  console.log('  - manager.hr@documind.ai     (DEPARTMENT_MANAGER / HR)');
  console.log('  - employee.sales@documind.ai (STANDARD_EMPLOYEE / SALES)');
}

const isEntryPoint = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(__filename);
if (isEntryPoint) {
  main().catch((error) => {
    console.error(`[ERROR] ${error.message}`);
    process.exit(1);
  });
}
