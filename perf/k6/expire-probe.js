// 자동 만료 배치가 도는 동안 "상관없는" 회차의 예매가 어떻게 되는지 보는 탐침.
// 초당 RATE명이 대기열 없는 회차(BOOK_SCHEDULE)의 서로 다른 빈 좌석을 하나씩 예매하고, 응답 시간·실패를 초 단위로 남긴다.
// 만료 대상 예약은 별도로 DB에 넣고(seed), 서버의 만료 주기(reservation.expiration-check-interval-ms)가 돌 때를 이 탐침이 덮도록 길게 돌린다.
// 실행 예: docker run --rm -i -e BASE_URL=http://host.docker.internal:8081 -e BOOK_SCHEDULE=301 -e DURATION=120s \
//          grafana/k6:1.0.0 run - < perf/k6/expire-probe.js
import http from 'k6/http';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
const BOOK_SCHEDULE = Number(__ENV.BOOK_SCHEDULE || 0);
const RATE = Number(__ENV.RATE || 2);
const DURATION = __ENV.DURATION || '120s';
const JWT_SECRET = __ENV.JWT_SECRET || 'perf-test-only-secret-key-at-least-32-characters';
const MEMBER_OFFSET = Number(__ENV.MEMBER_OFFSET || 95000);   // 만료 대상 seed(member 2~90001)와 겹치지 않게
const BOOKERS = RATE * parseInt(DURATION, 10);

const reserved = new Counter('reserve_success');
const failed = new Counter('reserve_failed');

export const options = {
  scenarios: {
    book: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION, preAllocatedVUs: 20, maxVUs: 400 },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: { 'http_req_duration{api:reserve}': ['p(95)<100000'] },   // 요약에 태그별로 보이게 (목표값 아님)
};

const JWT_HEADER = encoding.b64encode(JSON.stringify({ alg: 'HS384' }), 'rawurl');
function tokenOf(n) {
  const now = Math.floor(Date.now() / 1000);
  const payload = encoding.b64encode(JSON.stringify(
    { sub: `perf${n}`, memberId: n + 1, role: 'USER', iat: now, exp: now + 7200 }), 'rawurl');
  const unsigned = `${JWT_HEADER}.${payload}`;
  return `${unsigned}.${crypto.hmac('sha384', JWT_SECRET, unsigned, 'base64rawurl')}`;
}
const auth = (n, api) => ({ headers: { Authorization: `Bearer ${tokenOf(n)}`, 'Content-Type': 'application/json' }, tags: { api }, timeout: '120s' });

export function setup() {
  if (!BOOK_SCHEDULE) throw new Error('BOOK_SCHEDULE에 회차 id를 넣어 주세요');
  const seats = [];
  for (let page = 0; page < 10; page++) {
    const data = http.get(`${BASE_URL}/api/v1/schedules/${BOOK_SCHEDULE}/seats?page=${page}&size=100`, auth(MEMBER_OFFSET, 'setup')).json('data');
    data.filter((s) => s.status === 'AVAILABLE').forEach((s) => seats.push(s.seatId));
    if (data.length < 100) break;
  }
  if (seats.length < BOOKERS) throw new Error(`빈 좌석 ${seats.length}개 < 예매 인원 ${BOOKERS}`);
  return { seats };
}

export default function (data) {
  const i = exec.scenario.iterationInTest;
  if (i >= BOOKERS) return;
  const started = Date.now();
  const r = http.post(`${BASE_URL}/api/v1/reservations`, JSON.stringify({ seatIds: [data.seats[i]] }), auth(MEMBER_OFFSET + 1 + i, 'reserve'));
  // 초 단위 기록: 요청 시작 시각(UTC), 상태, 걸린 시간 -> 결과 파일에서 만료 배치 시간대와 맞춰 봄
  console.log(`PROBE ${new Date(started).toISOString()} ${r.status} ${r.timings.duration.toFixed(0)}`);
  if (r.status === 201) reserved.add(1);
  else failed.add(1);
}
