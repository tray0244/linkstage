// 재는 스크립트들이 함께 쓰는 값과 함수. 회차와 좌석 번호는 schedules.sql과 맞춘다.
import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';

export const BASE_URL = __ENV.BASE_URL || 'http://host.docker.internal:8080';
export const PEOPLE = Number(__ENV.PEOPLE || 100);
export const SEATS = Number(__ENV.SEATS || 500);
// 회차 번호가 좌석 수와 같다.
export const SCHEDULE_ID = SEATS;

const FIRST_SEAT_ID = 100001;
const MAX_PEOPLE = 10000;
const MAX_TRIES = 10;
// 재기 전에 1초에 이만큼씩 미리 접속한다. 컨테이너에서 한꺼번에 새로 연결하면 Docker Desktop이 일부를 거부한다.
const CONNECTS_PER_SECOND = 1000;
const CONNECT_SECONDS = Math.max(2, PEOPLE / CONNECTS_PER_SECOND);

if (![50, 500, 3000, 10000].includes(SEATS)) {
	throw new Error(`SEATS는 50, 500, 3000, 10000 중 하나여야 한다: ${SEATS}`);
}
if (!(PEOPLE >= 1 && PEOPLE <= MAX_PEOPLE)) {
	throw new Error(`PEOPLE은 1~${MAX_PEOPLE}이어야 한다: ${PEOPLE}`);
}

// PEOPLE명이 각자 한 번씩 한다. 같은 순간에 시작하는 것은 startTogether가 맡는다.
export function onceEach(maxDuration) {
	return {
		scenarios: { crowd: { executor: 'per-vu-iterations', vus: PEOPLE, iterations: 1, maxDuration } },
		summaryTrendStats: ['med', 'max', 'p(99)', 'count'],
		setupTimeout: '2m',
	};
}

// 모두 접속을 마치고 시작할 시각. setup()에서 한 번만 정한다. 사람이 많으면 k6가 준비하느라 늦으므로 10초를 더 둔다.
// 서버는 60초 동안 쓰지 않은 연결을 끊는다. 접속하는 시간과 더해 60초를 넘기지 않는다.
export function startTime() {
	return Date.now() + (CONNECT_SECONDS + 10) * 1000;
}

// 서버에 미리 접속해 두고 시작할 시각까지 기다린다. 예매 시각 전에 페이지를 열어 둔 사람과 같다.
// DB를 쓰지 않는 주소로 접속한다. 공연 목록처럼 DB를 쓰는 주소면 앱의 DB 연결이 모자라 답이 밀린다.
// 접속하지 못한 사람이 있으면 사람 수가 맞지 않으므로 재지 않고 끝낸다.
export function startTogether(startAt) {
	sleep(Math.random() * CONNECT_SECONDS);
	// 접속이 거부되거나 5초 안에 답이 없으면 다시 연다. 재는 요청(줄 서기, 좌석 잡기, 결제)은 다시 하지 않는다.
	const connect = { ...params(exec.vu.idInTest, 'connect'), timeout: '5s' };
	while (http.get(`${BASE_URL}/swagger-ui/index.html`, connect).status !== 200) {
		if (Date.now() > startAt) {
			break;
		}
		sleep(0.5);
	}
	const left = startAt - Date.now();
	if (left <= 0) {
		exec.test.abort('시작할 시각까지 접속하지 못한 사람이 있다');
	}
	sleep(left / 1000);
}

export function params(memberId, name) {
	return { headers: { 'Content-Type': 'application/json', 'X-Member-Id': String(memberId) }, tags: { name } };
}

// 회차를 초기화하고 좌석이 모두 있는지 확인한다. 좌석이 덜 들어갔으면 재지 않고 끝낸다.
export function resetAndCheckSeats() {
	reset();
	const seats = http.get(`${BASE_URL}/api/schedules/${SCHEDULE_ID}/seats`);
	const count = seats.status === 200 ? seats.json('seats').length : 0;
	if (count !== SEATS) {
		exec.test.abort(`회차 ${SCHEDULE_ID}의 좌석이 ${SEATS}개가 아니다: ${count}개. k6/schedules.sql을 넣었는지 본다`);
	}
}

// 대기열 스위치가 재려는 것과 같은지도 확인한다. 다르면 재지 않고 끝낸다.
export function prepareSchedule(queue) {
	resetAndCheckSeats();
	const me = http.get(`${BASE_URL}/api/schedules/${SCHEDULE_ID}/queue/me`, params(1, 'setup'));
	const actual = String(me.json('message')).includes('꺼져') ? 'off' : 'on';
	if (actual !== queue) {
		exec.test.abort(`대기열이 ${actual}이다. ${queue}로 재려면 앱을 APP_QUEUE_ENABLED=${queue === 'on'}로 다시 띄운다`);
	}
}

export function reset() {
	const res = http.post(`${BASE_URL}/api/test/schedules/${SCHEDULE_ID}/reset`);
	if (res.status !== 204) {
		exec.test.abort(`회차 초기화 실패: ${res.status} ${res.body}`);
	}
}

// 좌석 하나를 무작위로 골라 잡는다. 이미 잡힌 좌석이면 다른 좌석으로 최대 10번까지 해 본다.
// 요청마다 onResponse를 부른다. 잡으면 requestId를, 못 잡으면 null을 돌려준다.
export function holdRandomSeat(memberId, runId, onResponse) {
	const tried = new Set();
	for (let i = 0; i < MAX_TRIES; i++) {
		let seatId;
		do {
			seatId = FIRST_SEAT_ID + Math.floor(Math.random() * SEATS);
		} while (tried.has(seatId));
		tried.add(seatId);
		const requestId = `k6-${runId}-${memberId}-${i}`;
		const res = http.post(`${BASE_URL}/api/schedules/${SCHEDULE_ID}/holds`,
			JSON.stringify({ requestId, seatIds: [seatId] }), params(memberId, 'hold'));
		onResponse(res);
		if (res.status === 201) {
			return requestId;
		}
		if (res.status !== 409) {
			return null;
		}
	}
	return null;
}

// 예상한 코드가 아니면 종류별로 센다. 5xx는 서버 오류, 0은 응답을 받지 못한 것이다.
export function countBad(res, expected, counters) {
	if (expected.includes(res.status)) {
		return false;
	}
	if (res.status === 0) {
		counters.noResponse.add(1);
	} else if (res.status >= 500) {
		counters.serverError.add(1);
	} else {
		counters.unexpected.add(1);
	}
	console.warn(`회원 ${exec.vu.idInTest}: ${res.request.method} ${res.request.url} → ${res.status} ${res.body || res.error}`);
	return true;
}

export function value(data, metric, stat) {
	const found = data.metrics[metric];
	return found && found.values[stat] !== undefined ? Math.round(found.values[stat]) : 0;
}

// run.sh가 읽는 한 줄. 시간은 모두 밀리초다.
export function resultLine(result) {
	return { stdout: `RESULT ${JSON.stringify(result)}\n` };
}
