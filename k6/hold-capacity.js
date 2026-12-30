// 정원 재기. PEOPLE명이 같은 순간에 좌석 잡기를 누른다. 대기열을 끄고 잰다.
// 좌석 잡기 p99가 2초 안인 가장 큰 PEOPLE을 찾는다. 결제는 하지 않는다.
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { PEOPLE, SEATS, countBad, holdRandomSeat, onceEach, prepareSchedule, resultLine, startTime, startTogether, value } from './common.js';

const holdTime = new Trend('hold_time', true);
const held = new Counter('held');
const gaveUp = new Counter('gave_up');
const counters = {
	serverError: new Counter('server_error'),
	noResponse: new Counter('no_response'),
	unexpected: new Counter('unexpected'),
};

export const options = onceEach('3m');

export function setup() {
	prepareSchedule('off');
	return { runId: Date.now(), startAt: startTime() };
}

export default function (data) {
	startTogether(data.startAt);
	let bad = false;
	const requestId = holdRandomSeat(exec.vu.idInTest, data.runId, (res) => {
		if (res.status !== 0) {
			holdTime.add(res.timings.duration);
		}
		bad = countBad(res, [201, 409], counters);
	});
	if (requestId) {
		held.add(1);
	} else if (!bad) {
		gaveUp.add(1);
	}
}

export function handleSummary(data) {
	return resultLine({
		script: 'hold-capacity', queue: 'off', seats: SEATS, people: PEOPLE,
		holdP99: value(data, 'hold_time', 'p(99)'), holdMed: value(data, 'hold_time', 'med'),
		holdMax: value(data, 'hold_time', 'max'), holdRequests: value(data, 'hold_time', 'count'),
		held: value(data, 'held', 'count'), gaveUp: value(data, 'gave_up', 'count'),
		serverError: value(data, 'server_error', 'count'), noResponse: value(data, 'no_response', 'count'),
		unexpected: value(data, 'unexpected', 'count'),
	});
}
