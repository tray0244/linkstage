// 대기열 켬/끔 비교. PEOPLE명이 같은 순간에 몰려와 각자 한 번씩 예매한다.
// 줄 서기 → 2초마다 내 순번 확인 → 좌석 잡기 → 결제 준비 → 결제 승인. 토스는 가짜(Verification Version)다.
// 좌석을 10번 골라도 못 잡으면 예매 페이지에서 나간다. 나간 자리에는 다음 사람이 들어온다.
import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import {
	BASE_URL, PEOPLE, SCHEDULE_ID, SEATS, countBad, holdRandomSeat, onceEach, params, prepareSchedule, reset, resultLine,
	startTime, startTogether, value,
} from './common.js';

const QUEUE = __ENV.QUEUE;
if (!['on', 'off'].includes(QUEUE)) {
	throw new Error(`QUEUE는 on 또는 off여야 한다: ${QUEUE}`);
}
const POLL_SECONDS = 2;
const STUCK_MILLIS = 30000;

const holdTime = new Trend('hold_time', true);
const waitTime = new Trend('wait_time', true);
const reserved = new Counter('reserved');
const gaveUp = new Counter('gave_up');
const stuck = new Counter('stuck');
const counters = {
	serverError: new Counter('server_error'),
	noResponse: new Counter('no_response'),
	unexpected: new Counter('unexpected'),
};

export const options = onceEach('15m');

export function setup() {
	prepareSchedule(QUEUE);
	// 한 명이 먼저 예매해 본다. 가짜 토스가 꺼져 있으면 여기서 끝난다. 끄고 재면 진짜 토스를 수천 번 부르게 된다.
	const runId = Date.now();
	const admitted = waitForTurn(1, () => {});
	const requestId = admitted && holdRandomSeat(1, `${runId}-setup`, () => {});
	if (!requestId || pay(1, requestId, () => false) !== 200) {
		exec.test.abort('한 명도 예매하지 못했다. 앱을 TOSS_VERIFICATION_VERSION=true로 띄웠는지 본다');
	}
	reset();
	return { runId, startAt: startTime() };
}

export default function (data) {
	const memberId = exec.vu.idInTest;
	startTogether(data.startAt);
	const start = Date.now();
	if (!waitForTurn(memberId, (res) => countBad(res, [200], counters))) {
		return;
	}
	waitTime.add(Date.now() - start);

	let bad = false;
	const requestId = holdRandomSeat(memberId, data.runId, (res) => {
		if (res.status !== 0) {
			holdTime.add(res.timings.duration);
		}
		bad = countBad(res, [201, 409], counters);
	});
	if (requestId) {
		if (pay(memberId, requestId, (res) => countBad(res, [200], counters)) === 200) {
			reserved.add(1);
		}
		return;
	}
	if (!bad) {
		gaveUp.add(1);
	}
	countBad(http.del(`${BASE_URL}/api/schedules/${SCHEDULE_ID}/admission/me`, null, params(memberId, 'leave')), [204],
		counters);
}

// 줄을 서고 입장할 때까지 기다린다. 대기열이 꺼져 있으면 바로 입장한다. 오류가 나면 false다.
function waitForTurn(memberId, onResponse) {
	let res = http.post(`${BASE_URL}/api/schedules/${SCHEDULE_ID}/queue`, null, params(memberId, 'join'));
	let position = -1;
	let changedAt = Date.now();
	while (true) {
		onResponse(res);
		if (res.status !== 200) {
			return false;
		}
		const body = res.json();
		if (body.status === 'ADMITTED') {
			return true;
		}
		if (body.position !== position) {
			position = body.position;
			changedAt = Date.now();
		} else if (Date.now() - changedAt >= STUCK_MILLIS) {
			stuck.add(1);
			exec.test.abort(`줄이 멈췄다: 회원 ${memberId}의 순번이 30초 동안 ${position} 그대로다`);
		}
		sleep(POLL_SECONDS);
		res = http.get(`${BASE_URL}/api/schedules/${SCHEDULE_ID}/queue/me`, params(memberId, 'position'));
	}
}

// 결제 준비와 결제 승인을 쉬지 않고 부른다. 마지막 응답 코드를 돌려준다.
function pay(memberId, requestId, onResponse) {
	const prepared = http.post(`${BASE_URL}/api/payments`, JSON.stringify({ requestId }), params(memberId, 'prepare'));
	onResponse(prepared);
	if (prepared.status !== 200) {
		return prepared.status;
	}
	const { orderId, amount } = prepared.json();
	// payment_key는 결제마다 달라야 한다 (DB UNIQUE).
	const confirmed = http.post(`${BASE_URL}/api/payments/confirm`,
		JSON.stringify({ paymentKey: `k6-${orderId}`, orderId, amount }), params(memberId, 'confirm'));
	onResponse(confirmed);
	return confirmed.status;
}

export function handleSummary(data) {
	return resultLine({
		script: 'queue-compare', queue: QUEUE, seats: SEATS, people: PEOPLE,
		holdP99: value(data, 'hold_time', 'p(99)'), holdMed: value(data, 'hold_time', 'med'),
		holdMax: value(data, 'hold_time', 'max'), holdRequests: value(data, 'hold_time', 'count'),
		waitMed: value(data, 'wait_time', 'med'), waitP99: value(data, 'wait_time', 'p(99)'),
		waitMax: value(data, 'wait_time', 'max'),
		reserved: value(data, 'reserved', 'count'), gaveUp: value(data, 'gave_up', 'count'),
		serverError: value(data, 'server_error', 'count'), noResponse: value(data, 'no_response', 'count'),
		unexpected: value(data, 'unexpected', 'count'), stuck: value(data, 'stuck', 'count'),
	});
}
