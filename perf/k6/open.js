// 예매 오픈 순간 부하 테스트: VUS명이 한 회차(OPEN_SCHEDULE)에 동시에 들어와 좌석 화면을 열고 빈 좌석 하나를 예매 (겹치면 한 번 더)
//  - QUEUE=1 : 대기열 운영 중인 회차 (회차의 booking_open_at을 방금 전으로 둔 상태). 줄 서기 -> 1초마다 순번 확인 -> 입장하면 좌석 화면
//  - QUEUE=0 : 대기열 없이 바로 좌석 화면 (booking_open_at = NULL)
//  - 오픈 전(NOT_OPEN)이면 카운트다운 화면처럼 POLL_SECONDS마다 다시 줄 서기를 시도 -> booking_open_at을 미래로 두고 돌리면 오픈 순간 몰림을 재현
//  - queue_admitted: 입장 허가를 받고 들어간 인원 / queue_bypassed: 대기 중 대기열 운영 시간이 끝나(NO_QUEUE) 입장 허가 없이 예매로 간 인원
//  - 좌석 조회·예매 요청에 path 태그 (admitted / bypass / noqueue)
// 결과: 좌석 조회·예매 응답 시간, 사람마다 "오픈 후 결과(성공/매진)를 받기까지" 걸린 시간, 대기 시간
// 실행 예: docker run --rm -i -e BASE_URL=http://host.docker.internal:8081 -e VUS=1000 -e OPEN_SCHEDULE=30 -e QUEUE=1 grafana/k6:1.0.0 run - < perf/k6/open.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
const VUS = Number(__ENV.VUS || 1000);
const OPEN_SCHEDULE = Number(__ENV.OPEN_SCHEDULE || 0);
const QUEUE = __ENV.QUEUE === '1';
const PASSWORD = __ENV.PASSWORD || 'PerfAdmin1234!';
const MEMBER_OFFSET = Number(__ENV.MEMBER_OFFSET || 0);
const POLL_SECONDS = Number(__ENV.POLL_SECONDS || 1);

const reserved = new Counter('reserve_success');
const soldOut = new Counter('sold_out');
const failed = new Counter('reserve_failed');
const gaveUp = new Counter('reserve_conflict_gave_up');   // 두 번 다 409(남이 먼저 산 좌석)라 포기
const timeToResult = new Trend('time_to_result', true);
const queueWait = new Trend('queue_wait', true);
const admittedCount = new Counter('queue_admitted');
const bypassedCount = new Counter('queue_bypassed');

const JSON_HEADERS = { 'Content-Type': 'application/json' };

export const options = {
  scenarios: {
    open: { executor: 'per-vu-iterations', vus: VUS, iterations: 1, maxDuration: '10m' },
  },
  setupTimeout: '10m',
  summaryTrendStats: ['avg', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    // 태그별 지표를 요약에 따로 보이게 하려는 threshold (목표값 아님)
    'http_req_duration{api:seats}': ['p(95)<100000'],
    'http_req_duration{api:reserve}': ['p(95)<100000'],
    'http_req_duration{api:queue}': ['p(95)<100000'],
    'http_req_duration{api:seats,path:admitted}': ['p(95)<100000'],
    'http_req_duration{api:seats,path:bypass}': ['p(95)<100000'],
    'http_req_duration{api:reserve,path:admitted}': ['p(95)<100000'],
    'http_req_duration{api:reserve,path:bypass}': ['p(95)<100000'],
  },
};

export function setup() {
  if (!OPEN_SCHEDULE) throw new Error('OPEN_SCHEDULE에 회차 id를 넣어 주세요');
  const tokens = [];
  for (let i = 1; i <= VUS; i++) {
    const body = JSON.stringify({ loginId: `perf${MEMBER_OFFSET + i}`, password: PASSWORD });
    let res = http.post(`${BASE_URL}/api/v1/members/login`, body, { headers: JSON_HEADERS });
    // 연결 실패 한 번에 측정 전체가 멈추지 않게 다시 시도
    for (let retry = 0; res.status === 0 && retry < 5; retry++) {
      sleep(1);
      res = http.post(`${BASE_URL}/api/v1/members/login`, body, { headers: JSON_HEADERS });
    }
    tokens.push(res.json('accessToken'));
  }
  return { tokens };
}

function auth(token, api, path) {
  const tags = path ? { api, path } : { api };
  return { headers: Object.assign({ Authorization: `Bearer ${token}` }, JSON_HEADERS), tags };
}

// 좌석 화면처럼 전체 좌석을 페이지마다 받음
function availableSeats(token, path) {
  const free = [];
  for (let page = 0; page < 10; page++) {
    const r = http.get(`${BASE_URL}/api/v1/schedules/${OPEN_SCHEDULE}/seats?page=${page}&size=100`, auth(token, 'seats', path));
    if (r.status !== 200) return free;
    const data = r.json('data');
    data.filter((s) => s.status === 'AVAILABLE').forEach((s) => free.push(s.seatId));
    if (data.length < 100) break;
  }
  return free;
}

function joinQueue(token) {
  return http.post(`${BASE_URL}/api/v1/schedules/${OPEN_SCHEDULE}/queue`, null, auth(token, 'queue'));
}

// 줄을 서서 입장하거나 대기열 운영 시간이 끝날 때까지 기다림. { path, openedAt } 을 돌려줌
function waitInQueue(token) {
  // 1000명이 한꺼번에 연결하면 Docker 네트워크에서 연결 자체가 실패할 때가 있어 줄 서기는 다시 시도 (화면도 실패하면 다시 줄을 세움)
  let res = joinQueue(token);
  for (let retry = 0; res.status === 0 && retry < 5; retry++) {
    sleep(POLL_SECONDS);
    res = joinQueue(token);
  }
  let state = res.status === 0 ? 'NOT_OPEN' : res.json('state');
  // 카운트다운: 오픈 시각까지 기다렸다가 다시 줄 서기 (연결 실패도 다시 시도)
  while (state === 'NOT_OPEN') {
    sleep(POLL_SECONDS);
    res = joinQueue(token);
    state = res.status === 0 ? 'NOT_OPEN' : res.json('state');
  }
  const openedAt = Date.now();
  while (state === 'WAITING') {
    sleep(POLL_SECONDS);
    const me = http.get(`${BASE_URL}/api/v1/schedules/${OPEN_SCHEDULE}/queue/me`, auth(token, 'queue'));
    state = me.status === 0 ? 'WAITING' : me.json('state');   // 연결 실패는 대기 화면처럼 다음 주기에 다시 물어봄
  }
  queueWait.add(Date.now() - openedAt);
  check(state, { 'admitted or queue closed': (s) => s === 'ADMITTED' || s === 'NO_QUEUE' });
  if (state === 'ADMITTED') {
    admittedCount.add(1);
    return { path: 'admitted', openedAt };
  }
  if (state === 'NO_QUEUE') {
    bypassedCount.add(1);   // 기다리는 중에 대기열 운영 시간이 끝나 입장 허가 없이 예매로 감
  } else {
    console.warn(`예상 밖 상태: ${state}`);
  }
  return { path: 'bypass', openedAt };
}

export default function (data) {
  const token = data.tokens[exec.vu.idInTest - 1];
  const { path, openedAt } = QUEUE ? waitInQueue(token) : { path: 'noqueue', openedAt: Date.now() };

  for (let attempt = 0; attempt < 2; attempt++) {
    const free = availableSeats(token, path);
    if (free.length === 0) {
      soldOut.add(1);
      break;
    }
    const seatId = free[Math.floor(Math.random() * free.length)];
    const r = http.post(`${BASE_URL}/api/v1/reservations`, JSON.stringify({ seatIds: [seatId] }), auth(token, 'reserve', path));
    if (r.status === 201) {
      reserved.add(1);
      break;
    }
    if (r.status !== 409) {
      failed.add(1);
      console.warn(`reserve ${r.status} ${r.error || r.body}`);
      break;
    }
    // 409: 고르는 사이 다른 사람이 먼저 산 좌석 -> 좌석을 새로 받아 한 번 더
    if (attempt === 1) gaveUp.add(1);
  }
  timeToResult.add(Date.now() - openedAt);
}
