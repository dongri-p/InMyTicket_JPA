// 배포하는 동안 실패한 요청을 센다. 조회 초당 10건 + 예매→데모 결제(1.5초) 초당 1건
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';
const B = __ENV.BASE_URL, OFF = Number(__ENV.SEAT_OFFSET || 0), D = __ENV.DURATION || '150s';
const ok = new Counter('ok'), fail = new Counter('fail'), paid = new Counter('paid');
export const options = { insecureSkipTLSVerify: true, setupTimeout: '3m',
  scenarios: {
    browse: { executor: 'constant-arrival-rate', rate: 10, timeUnit: '1s', duration: D, preAllocatedVUs: 100, maxVUs: 400, exec: 'browse' },
    flow: { executor: 'constant-arrival-rate', rate: 1, timeUnit: '1s', duration: D, preAllocatedVUs: 30, maxVUs: 100, exec: 'flow' } },
  thresholds: { 'http_req_duration{api:browse}': ['max<1e9'], 'http_req_duration{api:pay}': ['max<1e9'], 'ok{api:browse}': ['count>=0'], 'ok{api:reserve}': ['count>=0'], 'ok{api:pay}': ['count>=0'],
    'fail{api:browse}': ['count>=0'], 'fail{api:reserve}': ['count>=0'], 'fail{api:pay}': ['count>=0'] },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'] };
const H = { 'Content-Type': 'application/json' };
export function setup() {
  const t = [];
  for (let i = 1; i <= 10; i++) t.push(http.post(`${B}/api/v1/members/login`, JSON.stringify({ loginId: `perf${i}`, password: 'SimAdmin1234!' }), { headers: H }).json('accessToken'));
  return t;
}
function rec(r, api, want) {
  if (r.status === want) { ok.add(1, { api }); return true; }
  fail.add(1, { api }); console.warn(`FAIL ${new Date().toISOString()} ${api} ${r.status} ${Math.round(r.timings.duration)}ms ${r.status ? String(r.body).replace(/\s+/g, ' ').slice(0, 80) : r.error}`);
  return false;
}
export function browse() { rec(http.get(`${B}/api/v1/performances?size=20`, { tags: { api: 'browse' } }), 'browse', 200); }
export function flow(t) {
  const n = exec.scenario.iterationInTest, h = { Authorization: `Bearer ${t[n % t.length]}`, ...H };
  const r = http.post(`${B}/api/v1/reservations`, JSON.stringify({ seatIds: [OFF + n + 1] }), { headers: h, tags: { api: 'reserve' } });
  if (!rec(r, 'reserve', 201)) return;
  const id = r.json('id');
  const p = http.post(`${B}/api/v1/payments`, JSON.stringify({ reservationId: id, provider: 'DEMO', paymentKey: `sim-${OFF}-${n}`, orderId: `imt-${id}-${OFF}-${n}`, amount: 10000 }), { headers: h, tags: { api: 'pay' } });
  if (rec(p, 'pay', 201)) paid.add(1);
}
