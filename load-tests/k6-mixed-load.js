import http from 'k6/http';
import { check, sleep } from 'k6';
import exec from 'k6/execution';
import { Rate, Trend, Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
// Local V3 dev seed fallback only; set K6_USER_PASSWORD via env for non-dev targets
const PASSWORD = __ENV.K6_USER_PASSWORD || 'DocuMind@2026!';
const RUN_ID = __ENV.K6_RUN_ID || String(Date.now());
const CACHED_USER_COUNT = Math.max(1, Number(__ENV.K6_CACHED_USERS || 40));
const UNCACHED_USER_COUNT = Math.max(1, Number(__ENV.K6_UNCACHED_USERS || 20));
const CACHED_ONLY = __ENV.K6_CACHED_ONLY === 'true';

const fiveXxRate = new Rate('five_xx_rate');
const cachedDurationMs = new Trend('cached_duration_ms', true);
const cachedTtftMs = new Trend('cached_ttft_ms', true);
const uncachedTtftMs = new Trend('uncached_ttft_ms', true);
const uncachedLatencyMs = new Trend('uncached_latency_ms', true);
const uploadStatusMs = new Trend('upload_status_ms', true);
const cachedHitsCount = new Counter('cached_l1_hits_count');
const uncachedMissesCount = new Counter('uncached_llm_streams_count');

const CACHED_QUESTION = 'Chính sách làm việc kết hợp toàn công ty cho phép làm việc từ xa tối đa bao nhiêu ngày mỗi tuần?';

const allScenarios = {
  cached_chats: {
    executor: 'per-vu-iterations',
    vus: 40,
    iterations: 1,
    maxDuration: '60s',
    exec: 'runCachedChat',
  },
  uncached_chats: {
    executor: 'per-vu-iterations',
    vus: 60,
    iterations: 1,
    maxDuration: '90s',
    exec: 'runUncachedChat',
  },
  concurrent_uploads: {
    executor: 'per-vu-iterations',
    vus: 20,
    iterations: 1,
    maxDuration: '60s',
    exec: 'runDepartmentUpload',
  },
};

const baseThresholds = {
  checks: ['rate==1'],
  five_xx_rate: ['rate==0'],
  http_req_failed: ['rate==0'],
  cached_duration_ms: ['p(95)<100'],
  cached_ttft_ms: ['p(95)<100'],
};

export const options = {
  setupTimeout: '120s',
  scenarios: CACHED_ONLY ? { cached_chats: allScenarios.cached_chats } : allScenarios,
  thresholds: CACHED_ONLY
    ? baseThresholds
    : Object.assign({}, baseThresholds, { uncached_ttft_ms: ['p(95)<2500'] }),
};

function login(email) {
  const res = http.post(
    `${BASE_URL}/api/v1/auth/login`,
    JSON.stringify({ email, password: PASSWORD }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'auth_login' } }
  );
  if (res.status !== 200) {
    throw new Error(`Login failed for ${email}: status=${res.status} body=${res.body}`);
  }
  return res.json('accessToken');
}

function parseDoneEvent(sseBody) {
  if (!sseBody) {
    return null;
  }
  const normalized = sseBody.replace(/\r\n/g, '\n');
  const frames = normalized.split('\n\n');
  for (let i = frames.length - 1; i >= 0; i--) {
    const lines = frames[i].split('\n');
    let eventName = '';
    const dataLines = [];
    for (const line of lines) {
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim();
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart());
      }
    }
    if (eventName === 'done' && dataLines.length > 0) {
      try {
        return JSON.parse(dataLines.join('\n'));
      } catch (_err) {
        return null;
      }
    }
  }
  return null;
}

function provisionDepartmentEmployees(adminToken, deptCode, emailPrefix, targetCount, initialTokens) {
  const deptRes = http.get(`${BASE_URL}/api/v1/admin/departments?q=${deptCode}&size=20`, {
    headers: { Authorization: `Bearer ${adminToken}` },
  });
  if (deptRes.status !== 200) {
    throw new Error(`Department lookup failed for ${deptCode}: status=${deptRes.status} body=${deptRes.body}`);
  }
  const departments = deptRes.json('items') || deptRes.json('content') || [];
  const dept = departments.find((d) => d.code === deptCode);
  if (!dept || !dept.id) {
    throw new Error(`${deptCode} department not found in response: ${deptRes.body}`);
  }

  const usersRes = http.get(
    `${BASE_URL}/api/v1/admin/users?departmentId=${dept.id}&role=STANDARD_EMPLOYEE&isActive=true&size=100`,
    { headers: { Authorization: `Bearer ${adminToken}` } }
  );
  if (usersRes.status !== 200) {
    throw new Error(`User lookup failed for ${deptCode}: status=${usersRes.status} body=${usersRes.body}`);
  }
  const existingUsers = usersRes.json('items') || usersRes.json('content') || [];
  const existingEmails = new Set(
    existingUsers
      .map((u) => (u.email || '').toLowerCase())
      .filter((email) => email.length > 0)
  );

  const tokens = initialTokens.slice();
  for (let i = 1; tokens.length < targetCount; i++) {
    const email = `${emailPrefix}.${i}@documind.ai`;
    if (!existingEmails.has(email)) {
      const createRes = http.post(
        `${BASE_URL}/api/v1/admin/users`,
        JSON.stringify({
          email,
          fullName: `K6 ${deptCode} Employee ${i}`,
          password: PASSWORD,
          role: 'STANDARD_EMPLOYEE',
          departmentId: dept.id,
          isActive: true,
        }),
        {
          headers: {
            Authorization: `Bearer ${adminToken}`,
            'Content-Type': 'application/json',
          },
          responseCallback: http.expectedStatuses(201, 409),
        }
      );
      if (createRes.status !== 201 && createRes.status !== 409) {
        throw new Error(`Create user ${email} failed: status=${createRes.status} body=${createRes.body}`);
      }
    }
    tokens.push(login(email));
  }
  return tokens;
}

export function setup() {
  const salesToken = login('employee.sales@documind.ai');
  const hrManagerToken = login('manager.hr@documind.ai');
  const adminToken = login('admin@documind.ai');

  const cachedTokens = provisionDepartmentEmployees(
    adminToken,
    'SALES',
    'k6.sales',
    CACHED_USER_COUNT,
    [salesToken]
  );
  const uncachedTokens = CACHED_ONLY
    ? []
    : provisionDepartmentEmployees(adminToken, 'IT', 'k6.it', UNCACHED_USER_COUNT, []);

  const listRes = http.get(`${BASE_URL}/api/v1/documents?q=k6-hybrid-policy&status=COMPLETED&size=5`, {
    headers: { Authorization: `Bearer ${salesToken}` },
  });
  let seedReady = false;
  if (listRes.status === 200) {
    const items = listRes.json('items') || listRes.json('content');
    seedReady = Array.isArray(items) && items.length > 0;
  }

  if (!seedReady) {
    const seedContent =
      `Tài liệu Chính sách Làm việc Kết hợp Toàn công ty (Hybrid Work Policy ${RUN_ID}).\n` +
      'Điều 1: Nhân viên chính thức sau khi hoàn tất thời gian thử việc được phép làm việc từ xa tối đa 2 ngày mỗi tuần.\n' +
      'Điều 2: Chế độ nghỉ phép năm tiêu chuẩn là 14 ngày có lương mỗi năm và gói bảo hiểm sức khỏe PVI Care.\n' +
      'Điều 3: Mọi yêu cầu hỗ trợ thiết bị văn phòng và quy trình bảo mật nội bộ tuân thủ quy định vận hành chung.';
    const uploadRes = http.post(
      `${BASE_URL}/api/v1/documents/upload?accessLevel=PUBLIC`,
      { file: http.file(seedContent, `k6-hybrid-policy-${RUN_ID}.txt`, 'text/plain') },
      { headers: { Authorization: `Bearer ${adminToken}` } }
    );
    if (uploadRes.status !== 202) {
      throw new Error(`Seed upload failed: status=${uploadRes.status} body=${uploadRes.body}`);
    }
    const docId = uploadRes.json('id');
    for (let attempt = 0; attempt < 45; attempt++) {
      const statusRes = http.get(`${BASE_URL}/api/v1/documents/${docId}/status`, {
        headers: { Authorization: `Bearer ${adminToken}` },
      });
      if (statusRes.status === 200 && statusRes.json('status') === 'COMPLETED') {
        seedReady = true;
        break;
      }
      sleep(1);
    }
    if (!seedReady) {
      throw new Error(`Seed document ${docId} did not reach COMPLETED within 45s`);
    }
  }

  // Warm SALES L1 exact cache twice and verify the second call hits L1
  const warmHeaders = {
    Authorization: `Bearer ${salesToken}`,
    'Content-Type': 'application/json',
    Accept: 'text/event-stream',
  };
  const warm1 = http.post(
    `${BASE_URL}/api/v1/chat/stream`,
    JSON.stringify({ question: CACHED_QUESTION }),
    { headers: warmHeaders, timeout: '30s' }
  );
  if (warm1.status !== 200) {
    throw new Error(`Warmup 1 failed: status=${warm1.status} body=${warm1.body}`);
  }
  const warm2 = http.post(
    `${BASE_URL}/api/v1/chat/stream`,
    JSON.stringify({ question: CACHED_QUESTION }),
    { headers: warmHeaders, timeout: '30s' }
  );
  const warm2Done = parseDoneEvent(warm2.body);
  if (!warm2Done || !warm2Done.cacheHit) {
    throw new Error(`Warmup 2 did not confirm L1 cache hit: status=${warm2.status} done=${JSON.stringify(warm2Done)}`);
  }

  return { salesToken, cachedTokens, uncachedTokens, hrManagerToken, adminToken };
}

export function runCachedChat(data) {
  const token = data.cachedTokens[exec.scenario.iterationInTest % data.cachedTokens.length];
  const res = http.post(
    `${BASE_URL}/api/v1/chat/stream`,
    JSON.stringify({ question: CACHED_QUESTION }),
    {
      headers: {
        Authorization: `Bearer ${token}`,
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
      },
      timeout: '30s',
      tags: { scenario: 'cached_chat' },
    }
  );
  fiveXxRate.add(res.status >= 500 || res.status === 0);

  cachedDurationMs.add(res.timings.duration);
  const done = parseDoneEvent(res.body);
  if (done && typeof done.ttftMs === 'number') {
    cachedTtftMs.add(done.ttftMs);
  }
  const ok = check(res, {
    'cached status is 200': (r) => r.status === 200,
    'cached has done event': () => done !== null,
    'cached hit L1': () => done !== null && done.cacheHit === true && done.cacheTier === 'L1',
  });
  if (ok && done) {
    cachedHitsCount.add(1);
  }
}

export function runUncachedChat(data) {
  const token = data.uncachedTokens[exec.scenario.iterationInTest % data.uncachedTokens.length];
  // Include a 3-segment code suffix so L2 semantic cache is bypassed while vector search still matches the seed policy
  const uniqueQuestion = `${CACHED_QUESTION} (hồ sơ đối chiếu SOP-K6-${RUN_ID}V${__VU}I${__ITER})`;
  const res = http.post(
    `${BASE_URL}/api/v1/chat/stream`,
    JSON.stringify({ question: uniqueQuestion }),
    {
      headers: {
        Authorization: `Bearer ${token}`,
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
      },
      timeout: '45s',
      tags: { scenario: 'uncached_chat' },
    }
  );
  fiveXxRate.add(res.status >= 500 || res.status === 0);

  const done = parseDoneEvent(res.body);
  if (done && typeof done.ttftMs === 'number') {
    uncachedTtftMs.add(done.ttftMs);
  }
  if (done && typeof done.latencyMs === 'number') {
    uncachedLatencyMs.add(done.latencyMs);
  }
  const ok = check(res, {
    'uncached status is 200': (r) => r.status === 200,
    'uncached has done event': () => done !== null,
    'uncached is cache miss': () => done !== null && done.cacheHit === false,
    'uncached is grounded': () => done !== null && done.abstained === false,
    'uncached has numeric ttftMs': () => done !== null && typeof done.ttftMs === 'number',
  });
  if (ok && done) {
    uncachedMissesCount.add(1);
  }
}

export function runDepartmentUpload(data) {
  const uniqueContent =
    `Tài liệu nội bộ phòng Nhân sự ${RUN_ID} VU ${__VU} ITER ${__ITER}.\n` +
    `Nội dung kiểm thử chịu tải upload đồng thời với mã định danh duy nhất HR-${RUN_ID}-${__VU}-${__ITER}.`;
  const res = http.post(
    `${BASE_URL}/api/v1/documents/upload?accessLevel=DEPARTMENT`,
    { file: http.file(uniqueContent, `k6-hr-dept-${RUN_ID}-vu${__VU}.txt`, 'text/plain') },
    {
      headers: { Authorization: `Bearer ${data.hrManagerToken}` },
      timeout: '30s',
      tags: { scenario: 'concurrent_upload' },
    }
  );
  fiveXxRate.add(res.status >= 500 || res.status === 0);
  uploadStatusMs.add(res.timings.duration);

  check(res, {
    'upload returns 202 Accepted': (r) => r.status === 202,
  });
}
