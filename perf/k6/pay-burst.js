// 실험 5: PG(토스) 승인 응답이 느릴 때 결제 API가 어떻게 되는지 보는 부하.
// 미리 만든 PENDING 예약 목록(PAY_FILE: [[reservationId, memberId, price], ...])을 초당 RATE건씩 결제한다.
// 서버는 --toss.base-url을 가짜 PG(perf/mock-pg/MockPg.java, 응답 지연 조절)로 띄운다.
// 동시에 초당 2번 다른 API(회차 좌석 조회)를 불러 결제와 상관없는 요청이 영향받는지도 본다.
// 실행 예: docker run --rm -i -v <dir>:/data -e PAY_FILE=/data/pay.json -e RATE=50 -e DURATION=20s -e PROBE_SCHEDULE=301 \
//          -e BASE_URL=http://host.docker.internal:8081 grafana/k6:1.0.0 run - < perf/k6/pay-burst.js
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
const RATE = Number(__ENV.RATE || 10);
const DURATION = __ENV.DURATION || '20s';
const PROBE_SCHEDULE = Number(__ENV.PROBE_SCHEDULE || 0);
const JWT_SECRET = __ENV.JWT_SECRET || 'perf-test-only-secret-key-at-least-32-characters';
const PAYS = JSON.parse(open(__ENV.PAY_FILE || '/data/pay.json'));
const TOTAL = RATE * parseInt(DURATION, 10);

const paid = new Counter('pay_201');
const unknown = new Counter('pay_result_unknown');   // 502 PAYMENT_RESULT_UNKNOWN: 결과 모름 -> 예약이 PROCESSING으로 남음
const otherFail = new Counter('pay_other_fail');

export const options = {
  scenarios: {
    pay: { executor: 'constant-arrival-rate', exec: 'pay', rate: RATE, timeUnit: '1s', duration: DURATION, preAllocatedVUs: Number(__ENV.PREALLOC || 50), maxVUs: 6000 },
    probe: { executor: 'constant-arrival-rate', exec: 'probe', rate: 2, timeUnit: '1s', duration: DURATION, preAllocatedVUs: 5, maxVUs: 50 },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {   // 요약에 태그별로 보이게 (목표값 아님)
    'http_req_duration{api:pay}': ['p(95)<1000000'],
    'http_req_duration{api:probe}': ['p(95)<1000000'],
  },
};

const JWT_HEADER = encoding.b64encode(JSON.stringify({ alg: 'HS384' }), 'rawurl');
function tokenOf(memberId) {
  const now = Math.floor(Date.now() / 1000);
  const payload = encoding.b64encode(JSON.stringify(
    { sub: `perf${memberId - 1}`, memberId, role: 'USER', iat: now, exp: now + 7200 }), 'rawurl');
  const unsigned = `${JWT_HEADER}.${payload}`;
  return `${unsigned}.${crypto.hmac('sha384', JWT_SECRET, unsigned, 'base64rawurl')}`;
}
const params = (memberId, api) => ({ headers: { Authorization: `Bearer ${tokenOf(memberId)}`, 'Content-Type': 'application/json' }, tags: { api }, timeout: '120s' });

export function setup() {
  if (PAYS.length < TOTAL) throw new Error(`예약 ${PAYS.length}건 < 결제 ${TOTAL}건`);
}

export function pay() {
  const i = exec.scenario.iterationInTest;
  if (i >= TOTAL) return;
  const [rid, memberId, price] = PAYS[i];
  const started = Date.now();
  const r = http.post(`${BASE_URL}/api/v1/payments`, JSON.stringify({
    reservationId: rid, provider: 'TOSS', paymentKey: `pk-${rid}`, orderId: `imt-${rid}-k6`, amount: price,
  }), params(memberId, 'pay'));
  let code = '';
  if (r.status !== 201) { try { code = r.json('code') || ''; } catch (e) { code = 'nobody'; } }
  console.log(`PAY ${new Date(started).toISOString()} ${r.status} ${code} ${r.timings.duration.toFixed(0)}`);
  if (r.status === 201) paid.add(1);
  else if (code === 'PAYMENT_RESULT_UNKNOWN') unknown.add(1);
  else otherFail.add(1);
}

export function probe() {
  if (!PROBE_SCHEDULE) return;
  http.get(`${BASE_URL}/api/v1/schedules/${PROBE_SCHEDULE}/seats?page=0&size=100`, params(2, 'probe'));
}
