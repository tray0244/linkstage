package com.linkstage.seat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.dto.HoldResponse;

// 같은 requestId 두 요청이 모두 DB 조회와 hold.lua를 지나 DB 저장에서 부딪히는 경우를 확인한다.
// 그냥 동시에 부르면 한쪽이 먼저 저장해 다른 쪽이 DB 조회에서 끝날 수 있다.
// 그래서 HoldRecorder.save를 spy로 감싸, 두 요청이 모두 저장 직전에 온 뒤에 함께 저장하게 한다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class SeatHoldReplayRaceTest {

	static final long SCHEDULE_1 = 1L;

	static final long SCHEDULE_2 = 2L;

	static final String REQUEST_ID = "req-race";

	static final String OTHER_CONTENT = "이미 다른 좌석으로 보낸 요청입니다. 좌석을 다시 골라 주세요.";

	@Autowired
	SeatHoldService service;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoSpyBean
	HoldRecorder holdRecorder;

	@BeforeEach
	void setUp() throws Exception {
		AdmissionTestHelper.admit(redis, SCHEDULE_1, 1, 2);
		AdmissionTestHelper.admit(redis, SCHEDULE_2, 1, 2);
		CyclicBarrier bothAtSave = new CyclicBarrier(2);
		doAnswer(invocation -> {
			bothAtSave.await(10, TimeUnit.SECONDS);
			return invocation.callRealMethod();
		}).when(holdRecorder).save(any());
	}

	@AfterEach
	void cleanUp() {
		for (long scheduleId : List.of(SCHEDULE_1, SCHEDULE_2)) {
			redis.delete("queue_active:{" + scheduleId + "}");
			redis.delete(redis.keys("schedule_seat:{" + scheduleId + "}:*"));
			redis.delete(redis.keys("hold_request:{" + scheduleId + "}:*"));
			jdbc.update(
					"DELETE sh FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id WHERE g.schedule_id = ?",
					scheduleId);
			jdbc.update("DELETE FROM hold_group WHERE schedule_id = ?", scheduleId);
		}
	}

	@Test
	void 다른_회차로_동시에_보내면_진_요청은_400이고_그_회차의_좌석과_멱등키가_남지_않는다() throws Exception {
		List<Object> results = runTogether(
				() -> service.hold(1L, SCHEDULE_1, new HoldRequest(REQUEST_ID, List.of(1L, 2L))),
				() -> service.hold(1L, SCHEDULE_2, new HoldRequest(REQUEST_ID, List.of(3L, 4L))));

		assertThat(rows()).isEqualTo(1);
		long winner = jdbc.queryForObject("SELECT schedule_id FROM hold_group WHERE request_id = ?", Long.class,
				REQUEST_ID);
		long loser = winner == SCHEDULE_1 ? SCHEDULE_2 : SCHEDULE_1;
		List<Long> winnerSeats = winner == SCHEDULE_1 ? List.of(1L, 2L) : List.of(3L, 4L);
		List<Long> loserSeats = winner == SCHEDULE_1 ? List.of(3L, 4L) : List.of(1L, 2L);

		for (Long seatId : winnerSeats) {
			assertThat(seat(winner, seatId)).isEqualTo("HELD:" + REQUEST_ID);
		}
		assertThat(redis.opsForValue().get(idemKey(winner))).isEqualTo("OK");
		for (Long seatId : loserSeats) {
			assertThat(seat(loser, seatId)).isNull();
		}
		assertThat(redis.hasKey(idemKey(loser))).isFalse();
		assertThat(results).filteredOn(HoldResponse.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(r -> isError(r, OTHER_CONTENT)).hasSize(1);
	}

	// 두 요청의 requestId가 같아 release.lua로는 주인을 가릴 수 없다.
	// 겹친 좌석 2는 먼저 저장된 기록의 좌석이므로 진 요청이 풀면 안 된다.
	@Test
	void 같은_회차에_겹친_좌석으로_동시에_보내면_진_요청은_400이고_겹친_좌석은_남는다() throws Exception {
		List<Object> results = runTogether(
				() -> service.hold(1L, SCHEDULE_1, new HoldRequest(REQUEST_ID, List.of(1L, 2L))),
				() -> service.hold(1L, SCHEDULE_1, new HoldRequest(REQUEST_ID, List.of(2L, 3L))));

		assertThat(rows()).isEqualTo(1);
		List<Long> saved = jdbc.queryForList("SELECT ss.seat_id FROM seat_hold sh"
				+ " JOIN hold_group g ON g.id = sh.hold_group_id JOIN schedule_seat ss ON ss.id = sh.schedule_seat_id"
				+ " WHERE g.request_id = ? ORDER BY ss.seat_id", Long.class, REQUEST_ID);
		long loserOnlySeat = saved.equals(List.of(1L, 2L)) ? 3L : 1L;

		assertThat(seat(SCHEDULE_1, 2L)).isEqualTo("HELD:" + REQUEST_ID);
		assertThat(seat(SCHEDULE_1, loserOnlySeat)).isNull();
		assertThat(results).filteredOn(HoldResponse.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(r -> isError(r, OTHER_CONTENT)).hasSize(1);
	}

	@Test
	void 같은_내용을_다른_회원이_동시에_보내면_먼저_저장된_좌석은_남고_다른_회원은_400이다() throws Exception {
		HoldRequest request = new HoldRequest(REQUEST_ID, List.of(1L, 2L));

		List<Object> results = runTogether(() -> service.hold(1L, SCHEDULE_1, request),
				() -> service.hold(2L, SCHEDULE_1, request));

		assertThat(rows()).isEqualTo(1);
		assertThat(results).filteredOn(HoldResponse.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(r -> isError(r, "이미 사용된 requestId입니다.")).hasSize(1);
		assertThat(seat(SCHEDULE_1, 1L)).isEqualTo("HELD:" + REQUEST_ID);
		assertThat(seat(SCHEDULE_1, 2L)).isEqualTo("HELD:" + REQUEST_ID);
	}

	@Test
	void 같은_내용을_같은_회원이_동시에_보내면_둘_다_같은_결과이고_좌석은_남는다() throws Exception {
		HoldRequest request = new HoldRequest(REQUEST_ID, List.of(1L, 2L));

		List<Object> results = runTogether(() -> service.hold(1L, SCHEDULE_1, request),
				() -> service.hold(1L, SCHEDULE_1, request));

		assertThat(rows()).isEqualTo(1);
		assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOfSatisfying(HoldResponse.class,
				h -> assertThat(h.seatIds()).containsExactly(1L, 2L)));
		assertThat(seat(SCHEDULE_1, 1L)).isEqualTo("HELD:" + REQUEST_ID);
		assertThat(seat(SCHEDULE_1, 2L)).isEqualTo("HELD:" + REQUEST_ID);
	}

	private long rows() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM hold_group WHERE request_id = ?", Long.class, REQUEST_ID);
	}

	private String seat(long scheduleId, long seatId) {
		return redis.opsForValue().get("schedule_seat:{" + scheduleId + "}:" + seatId);
	}

	private static String idemKey(long scheduleId) {
		return "hold_request:{" + scheduleId + "}:" + REQUEST_ID;
	}

	private static boolean isError(Object result, String message) {
		return result instanceof BusinessException e && e.getErrorCode() == ErrorCode.INVALID_REQUEST
				&& e.getMessage().equals(message);
	}

	// 두 작업을 같은 순간에 출발시키고, 결과나 BusinessException을 모아 돌려준다.
	private static List<Object> runTogether(Callable<Object> first, Callable<Object> second) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(2);
		CyclicBarrier barrier = new CyclicBarrier(2);
		try {
			Future<Object> a = pool.submit(() -> run(barrier, first));
			Future<Object> b = pool.submit(() -> run(barrier, second));
			return List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
		}
		finally {
			pool.shutdown();
		}
	}

	private static Object run(CyclicBarrier barrier, Callable<Object> task) throws Exception {
		barrier.await();
		try {
			return task.call();
		}
		catch (BusinessException e) {
			return e;
		}
	}

}
