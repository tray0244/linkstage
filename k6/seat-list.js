// 좌석 현황 속도. PEOPLE명(정원)이 같은 순간에 좌석 현황을 연다. 대기열 스위치와 관계없다.
import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import {
	BASE_URL, PEOPLE, SCHEDULE_ID, SEATS, countBad, onceEach, params, resetAndCheckSeats, resultLine, startTime,
	startTogether, value,
} from './common.js';

const listTime = new Trend('list_time', true);
const listed = new Counter('listed');
const counters = {
	serverError: new Counter('server_error'),
	noResponse: new Counter('no_response'),
	unexpected: new Counter('unexpected'),
};

export const options = onceEach('3m');

export function setup() {
	resetAndCheckSeats();
	return { startAt: startTime() };
}

export default function (data) {
	startTogether(data.startAt);
	// 10,000석의 응답은 압축을 풀면 1MB쯤이다. k6의 메모리를 아끼려고 받은 뒤 버린다.
	const request = { ...params(1, 'seats'), responseType: 'none' };
	// 브라우저처럼 압축해서 받는다. k6는 이 헤더를 스스로 보내지 않는다.
	request.headers['Accept-Encoding'] = 'gzip';
	const res = http.get(`${BASE_URL}/api/schedules/${SCHEDULE_ID}/seats`, request);
	if (!countBad(res, [200], counters)) {
		listed.add(1);
		listTime.add(res.timings.duration);
	}
}

export function handleSummary(data) {
	return resultLine({
		script: 'seat-list', seats: SEATS, people: PEOPLE,
		listP99: value(data, 'list_time', 'p(99)'), listMed: value(data, 'list_time', 'med'),
		listMax: value(data, 'list_time', 'max'), listed: value(data, 'listed', 'count'),
		serverError: value(data, 'server_error', 'count'), noResponse: value(data, 'no_response', 'count'),
		unexpected: value(data, 'unexpected', 'count'),
	});
}
