// 대기열 순번 조회 부하: WAITERS명이 줄에 서서 대기 화면처럼 2초마다 내 순번을 물어보는 동안,
// 대기열이 없는 다른 회차(BOOK_SCHEDULE)에서 예매하는 사람의 좌석 조회·예매 응답이 어떻게 되는지 잰다.
//  - poll: 대기 화면의 setInterval처럼 응답을 기다리지 않고 일정 간격으로 요청 (초당 WAITERS / POLL_SECONDS건)
//          한 사람이 POLL_SECONDS마다 한 번씩 묻도록 반복 순서대로 토큰을 돌려 씀
//  - book: 초당 BOOK_RATE명이 좌석 첫 페이지를 받고 서로 겹치지 않는 빈 좌석 하나를 예매
//  - 서버는 입장 속도를 낮춰(booking-queue.admit-per-second=1) 측정 중 대기자가 거의 줄지 않게 띄운다
// 준비: QUEUE_SCHEDULE은 booking_open_at을 방금 전으로(대기열 운영 중), BOOK_SCHEDULE은 booking_open_at = NULL
// 실행 예: docker run --rm -i -e BASE_URL=http://host.docker.internal:8081 -e WAITERS=3000 -e QUEUE_SCHEDULE=300 \
//          -e BOOK_SCHEDULE=301 grafana/k6:1.0.0 run - < perf/k6/poll.js
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';
import exec from 'k6/execution';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
const WAITERS = Number(__ENV.WAITERS || 1000);
const QUEUE_SCHEDULE = Number(__ENV.QUEUE_SCHEDULE || 0);
const BOOK_SCHEDULE = Number(__ENV.BOOK_SCHEDULE || 0);
const POLL_SECONDS = Number(__ENV.POLL_SECONDS || 2);
const BOOK_RATE = Number(__ENV.BOOK_RATE || 5);
const DURATION = __ENV.DURATION || '60s';
const DURATION_SECONDS = parseInt(DURATION, 10);
// 성능 측정용 서버를 띄울 때 넣은 JWT_SECRET (perf/README.md). 수천 명 로그인(BCrypt) 대신 토큰을 직접 만든다 - 필터는 서명만 확인
const JWT_SECRET = __ENV.JWT_SECRET || 'perf-test-only-secret-key-at-least-32-characters';
const MEMBER_OFFSET = Number(__ENV.MEMBER_OFFSET || 0);
const BOOKERS = BOOK_RATE * DURATION_SECONDS;

const pollFailed = new Counter('poll_failed');          // 200이 아니거나 연결 실패
const pollNotWaiting = new Counter('poll_not_waiting'); // 입장(ADMITTED) 등 WAITING이 아닌 응답
const reserved = new Counter('reserve_success');
const reserveFailed = new Counter('reserve_failed');

const JSON_HEADERS = { 'Content-Type': 'application/json' };

export const options = {
  scenarios: {
    poll: {
      executor: 'constant-arrival-rate', exec: 'poll',
      rate: WAITERS, timeUnit: `${POLL_SECONDS}s`, duration: DURATION,
      preAllocatedVUs: Math.min(WAITERS, 500), maxVUs: Math.min(WAITERS, 3000),   // 서버가 밀리면 동시 요청이 3000에서 막히고 나머지는 dropped_iterations로 셈
    },
    book: {
      executor: 'constant-arrival-rate', exec: 'book',
      rate: BOOK_RATE, timeUnit: '1s', duration: DURATION,
      preAllocatedVUs: 50, maxVUs: 300,
    },
  },
  setupTimeout: '15m',
  summaryTrendStats: ['avg', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    // 태그별 지표를 요약에 따로 보이게 하려는 threshold (목표값 아님)
    'http_req_duration{api:poll}': ['p(95)<100000'],
    'http_req_duration{api:seats}': ['p(95)<100000'],
    'http_req_duration{api:reserve}': ['p(95)<100000'],
  },
};

// 회원 perf{n}의 토큰 (시드 데이터에서 member_id = n + 1, 서버와 같은 HS384)
const JWT_HEADER = encoding.b64encode(JSON.stringify({ alg: 'HS384' }), 'rawurl');
function tokenOf(n) {
  const now = Math.floor(Date.now() / 1000);
  const payload = encoding.b64encode(JSON.stringify(
    { sub: `perf${n}`, memberId: n + 1, role: 'USER', iat: now, exp: now + 3600 }), 'rawurl');
  const unsigned = `${JWT_HEADER}.${payload}`;
  return `${unsigned}.${crypto.hmac('sha384', JWT_SECRET, unsigned, 'base64rawurl')}`;
}
const waiterToken = (i) => tokenOf(MEMBER_OFFSET + 1 + i);
const bookerToken = (i) => tokenOf(MEMBER_OFFSET + WAITERS + 1 + i);

function auth(token, api) {
  return { headers: Object.assign({ Authorization: `Bearer ${token}` }, JSON_HEADERS), tags: { api } };
}

export function setup() {
  if (!QUEUE_SCHEDULE || !BOOK_SCHEDULE) throw new Error('QUEUE_SCHEDULE, BOOK_SCHEDULE에 회차 id를 넣어 주세요');
  // 전원 줄 서기 (100명씩)
  for (let start = 0; start < WAITERS; start += 100) {
    const reqs = [];
    for (let i = start; i < Math.min(start + 100, WAITERS); i++) {
      reqs.push(['POST', `${BASE_URL}/api/v1/schedules/${QUEUE_SCHEDULE}/queue`, null, auth(waiterToken(i), 'join')]);
    }
    http.batch(reqs).forEach((r, i) => {
      if (r.status !== 200 || r.json('state') !== 'WAITING') {
        throw new Error(`줄 서기 실패 ${start + i}: ${r.status} ${r.body}`);
      }
    });
  }

  // 예매용 빈 좌석 (예매하는 사람마다 다른 좌석 - 409 경합 없이 응답 시간만 보려고)
  const seats = [];
  for (let page = 0; page < 10; page++) {
    const r = http.get(`${BASE_URL}/api/v1/schedules/${BOOK_SCHEDULE}/seats?page=${page}&size=100`, auth(bookerToken(0), 'setup'));
    const data = r.json('data');
    data.filter((s) => s.status === 'AVAILABLE').forEach((s) => seats.push(s.seatId));
    if (data.length < 100) break;
  }
  if (seats.length < BOOKERS) throw new Error(`빈 좌석 ${seats.length}개 < 예매 인원 ${BOOKERS}`);
  return { seats };
}

export function poll(data) {
  const i = exec.scenario.iterationInTest;
  const token = waiterToken(i % WAITERS);
  const r = http.get(`${BASE_URL}/api/v1/schedules/${QUEUE_SCHEDULE}/queue/me`, auth(token, 'poll'));
  if (r.status !== 200) {
    pollFailed.add(1);
    return;
  }
  if (r.json('state') !== 'WAITING') pollNotWaiting.add(1);
}

export function book(data) {
  const i = exec.scenario.iterationInTest;
  if (i >= BOOKERS) return;
  const token = bookerToken(i);
  http.get(`${BASE_URL}/api/v1/schedules/${BOOK_SCHEDULE}/seats?page=0&size=100`, auth(token, 'seats'));
  const r = http.post(`${BASE_URL}/api/v1/reservations`, JSON.stringify({ seatIds: [data.seats[i]] }), auth(token, 'reserve'));
  check(r, { 'reserve 201': (x) => x.status === 201 });
  if (r.status === 201) reserved.add(1);
  else {
    reserveFailed.add(1);
    console.warn(`reserve ${r.status} ${r.error || r.body}`);
  }
}
