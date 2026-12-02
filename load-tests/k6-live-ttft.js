import http from 'k6/http';
import { check } from 'k6';
import { Rate, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
// Local V3 dev seed fallback only; set K6_USER_PASSWORD via env for non-dev targets
const PASSWORD = __ENV.K6_USER_PASSWORD || 'DocuMind@2026!';
const RUN_ID = __ENV.K6_RUN_ID || String(Date.now());
const VUS = Number(__ENV.K6_LIVE_VUS || 4);

const fiveXxRate = new Rate('five_xx_rate');
const liveTtftMs = new Trend('live_ttft_ms', true);
const liveLatencyMs = new Trend('live_latency_ms', true);

export const options = {
  scenarios: {
    live_provider_ttft: {
      executor: 'per-vu-iterations',
      vus: VUS,
      iterations: 1,
      maxDuration: '60s',
    },
  },
  thresholds: {
    checks: ['rate==1'],
    five_xx_rate: ['rate==0'],
    http_req_failed: ['rate==0'],
    live_ttft_ms: ['p(95)<2500'],
  },
};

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

export function setup() {
  const loginRes = http.post(
    `${BASE_URL}/api/v1/auth/login`,
    JSON.stringify({ email: 'employee.sales@documind.ai', password: PASSWORD }),
    { headers: { 'Content-Type': 'application/json' } }
  );
  if (loginRes.status !== 200) {
    throw new Error(`Login failed: status=${loginRes.status} body=${loginRes.body}`);
  }
  return { accessToken: loginRes.json('accessToken') };
}

export default function (data) {
  const question = `Chính sách làm việc kết hợp toàn công ty cho phép làm việc từ xa tối đa bao nhiêu ngày mỗi tuần? (live SOP-LIVE-${RUN_ID}V${__VU})`;
  const res = http.post(
    `${BASE_URL}/api/v1/chat/stream`,
    JSON.stringify({ question }),
    {
      headers: {
        Authorization: `Bearer ${data.accessToken}`,
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
      },
      timeout: '45s',
    }
  );
  fiveXxRate.add(res.status >= 500 || res.status === 0);

  const done = parseDoneEvent(res.body);
  if (done && typeof done.ttftMs === 'number') {
    liveTtftMs.add(done.ttftMs);
  }
  if (done && typeof done.latencyMs === 'number') {
    liveLatencyMs.add(done.latencyMs);
  }
  check(res, {
    'live chat status is 200': (r) => r.status === 200,
    'live chat has done event': () => done !== null,
    'live chat is uncached': () => done !== null && done.cacheHit === false,
    'live chat has ttftMs': () => done !== null && typeof done.ttftMs === 'number',
  });
}
