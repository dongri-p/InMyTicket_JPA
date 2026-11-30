// 대기 화면 클라이언트 흉내: WAITERS명이 줄에 서서 각자 순번을 물어보다가 입장(ADMITTED)하면 멈춘다.
// poll.js는 "모두 POLL_SECONDS마다" 고정 비율로 쏘지만, 여기서는 사람마다 다음 조회 시각을 따로 들고 있어서
// 서버가 알려 준 간격(nextPollSeconds)을 따를 수 있다 (실험 2 (b)).
//  - MODE=fixed : 응답을 받고 POLL_SECONDS 뒤에 다시 물음 (수정 전 화면)
//  - MODE=server: 응답을 받고 nextPollSeconds 뒤에 다시 물음 (수정 후 화면). 값이 없으면 POLL_SECONDS
//  - VU 하나가 대기자 PER_VU명을 맡아, 조회할 때가 된 사람들의 요청을 한 번에 보내고 다음 조회 시각까지 쉰다
//  - 입장을 알게 되기까지 걸린 시간 = 입장 TTL - 처음 ADMITTED를 받았을 때 남은 시간 (WAITING을 본 뒤 입장한 사람만, 1초 단위)
// 서버는 실제 입장 속도(booking-queue.admit-per-second=20)로 띄워 측정 중 순번이 앞으로 당겨지게 한다
// 실행 예: docker run --rm -i -e BASE_URL=http://host.docker.internal:8081 -e WAITERS=10000 -e QUEUE_SCHEDULE=300 \
//          -e MODE=server grafana/k6:1.0.0 run - < perf/k6/poll-client.js
import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
const WAITERS = Number(__ENV.WAITERS || 1000);
const QUEUE_SCHEDULE = Number(__ENV.QUEUE_SCHEDULE || 0);
const MODE = __ENV.MODE || 'fixed';
const POLL_SECONDS = Number(__ENV.POLL_SECONDS || 2);
const PER_VU = Number(__ENV.PER_VU || 20);
const DURATION = __ENV.DURATION || '120s';
const ADMISSION_TTL_SECONDS = Number(__ENV.ADMISSION_TTL_SECONDS || 600);   // booking-queue.admission-ttl-minutes = 10
const JWT_SECRET = __ENV.JWT_SECRET || 'perf-test-only-secret-key-at-least-32-characters';
const MEMBER_OFFSET = Number(__ENV.MEMBER_OFFSET || 0);
const VUS = Math.ceil(WAITERS / PER_VU);

if (MODE !== 'fixed' && MODE !== 'server') throw new Error(`MODE는 fixed 또는 server: ${MODE}`);

const pollFailed = new Counter('poll_failed');           // 200이 아니거나 연결 실패
const admittedSeen = new Counter('admitted_seen');       // 대기 중이던 사람이 입장을 확인한 수
const noticeDelay = new Trend('admit_notice_delay_s');   // 입장 후 화면이 알게 되기까지(초)
const pollGap = new Trend('poll_gap_s');                 // 같은 사람이 다시 물어본 간격(초)
const tierPolls = {
  2: new Counter('polls_gap_2s'), 5: new Counter('polls_gap_5s'), 10: new Counter('polls_gap_10s'),
};

export const options = {
  scenarios: {
    client: { executor: 'constant-vus', exec: 'client', vus: VUS, duration: DURATION, gracefulStop: '15s' },
  },
  setupTimeout: '15m',
  summaryTrendStats: ['avg', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    'http_reqs{api:poll}': ['count>=0'],
    'http_req_duration{api:poll}': ['p(95)<100000'],   // 태그별 지표를 요약에 따로 보이게 하려는 threshold (목표값 아님)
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
const params = (token, api) => ({ headers: { Authorization: `Bearer ${token}` }, tags: { api } });

export function setup() {
  if (!QUEUE_SCHEDULE) throw new Error('QUEUE_SCHEDULE에 회차 id를 넣어 주세요');
  for (let start = 0; start < WAITERS; start += 100) {
    const reqs = [];
    for (let i = start; i < Math.min(start + 100, WAITERS); i++) {
      reqs.push(['POST', `${BASE_URL}/api/v1/schedules/${QUEUE_SCHEDULE}/queue`, null, params(waiterToken(i), 'join')]);
    }
    http.batch(reqs).forEach((r, i) => {
      if (r.status !== 200) throw new Error(`줄 서기 실패 ${start + i}: ${r.status} ${r.body}`);
    });
  }
}

// VU마다 따로 갖는 상태 (k6는 VU마다 JS 런타임이 따로라 전역 변수가 VU별)
let mine = null;

function init() {
  // constant-vus 한 시나리오라 idInTest가 1..VUS
  const first = (exec.vu.idInTest - 1) * PER_VU;
  const now = Date.now() / 1000;
  mine = [];
  for (let i = first; i < Math.min(first + PER_VU, WAITERS); i++) {
    // 처음 조회 시각을 POLL_SECONDS 안에 흩뿌림 (화면을 연 시각이 사람마다 다름)
    mine.push({ i, token: waiterToken(i), nextAt: now + Math.random() * POLL_SECONDS, lastAt: 0, sawWaiting: false, done: false });
  }
}

export function client() {
  if (mine === null) init();
  const now = Date.now() / 1000;
  const due = mine.filter((w) => !w.done && w.nextAt <= now);
  if (due.length > 0) {
    const url = `${BASE_URL}/api/v1/schedules/${QUEUE_SCHEDULE}/queue/me`;
    const res = http.batch(due.map((w) => ['GET', url, null, params(w.token, 'poll')]));
    const arrived = Date.now() / 1000;
    res.forEach((r, k) => {
      const w = due[k];
      if (w.lastAt > 0) pollGap.add(now - w.lastAt);
      w.lastAt = now;
      if (r.status !== 200) {
        pollFailed.add(1);
        w.nextAt = arrived + POLL_SECONDS;
        return;
      }
      const body = r.json();
      if (body.state === 'WAITING') {
        w.sawWaiting = true;
        const gap = MODE === 'server' && body.nextPollSeconds ? body.nextPollSeconds : POLL_SECONDS;
        if (tierPolls[gap]) tierPolls[gap].add(1);
        w.nextAt = arrived + gap;   // 화면은 응답을 받은 뒤 setTimeout으로 다음 조회를 잡음
        return;
      }
      w.done = true;   // ADMITTED 등 대기가 끝난 응답이면 그만 물어봄
      if (body.state === 'ADMITTED' && w.sawWaiting) {
        admittedSeen.add(1);
        noticeDelay.add(ADMISSION_TTL_SECONDS - body.admissionExpiresInSeconds);
      }
    });
  }
  const pending = mine.filter((w) => !w.done);
  if (pending.length === 0) {
    sleep(1);
    return;
  }
  const nextAt = Math.min(...pending.map((w) => w.nextAt));
  sleep(Math.min(Math.max(nextAt - Date.now() / 1000, 0.01), 1));
}
