package com.linkstage.seat.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.linkstage.TestcontainersConfiguration;

// Testcontainers가 띄운 실제 Redis에서 unconfirm.lua를 검증한다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class SeatUnconfirmConcurrencyTest {

	@Autowired
	SeatHoldStore store;

	@Autowired
	StringRedisTemplate redis;

	long scheduleId;

	// 테스트마다 다른 회차를 써서 서로의 키가 겹치지 않게 한다.
	@BeforeEach
	void setUp() {
		scheduleId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
	}

	@Test
	void 내가_확정한_좌석을_되돌리면_다른_요청이_잡을_수_있다() {
		store.hold(scheduleId, List.of(1L, 2L), "mine");
		assertThat(store.confirm(scheduleId, List.of(1L, 2L), "mine")).isTrue();
		assertThat(store.hold(scheduleId, List.of(1L, 2L), "too-early")).isFalse();

		assertThat(store.unconfirm(scheduleId, List.of(1L, 2L), "mine")).isEqualTo(2);

		assertThat(store.hold(scheduleId, List.of(1L, 2L), "other")).isTrue();
	}

	@Test
	void 내가_확정한_좌석만_지우고_남의_확정과_선점은_그대로_둔다() {
		set(1, "RESERVED:mine");
		set(2, "RESERVED:other");
		set(3, "HELD:other");
		set(4, "HELD:mine");

		assertThat(store.unconfirm(scheduleId, List.of(1L, 2L, 3L, 4L), "mine")).isEqualTo(1);

		assertThat(get(1)).isNull();
		assertThat(get(2)).isEqualTo("RESERVED:other");
		assertThat(get(3)).isEqualTo("HELD:other");
		assertThat(get(4)).isEqualTo("HELD:mine");
	}

	// 되돌리기가 두 번 겹친 사이에 다른 사람이 그 좌석을 잡는 상황.
	// 값을 보는 것과 지우는 것이 한 번에 되지 않으면, 늦은 되돌리기가 방금 잡힌 남의 선점을 지운다.
	@Test
	void 되돌리기_두_번과_다른_사람의_잡기가_겹쳐도_남의_선점은_지워지지_않는다() throws Exception {
		int seats = 200;
		ExecutorService pool = Executors.newFixedThreadPool(3);
		try {
			for (long seatId = 1; seatId <= seats; seatId++) {
				List<Long> seat = List.of(seatId);
				String mine = "mine-" + seatId;
				String other = "other-" + seatId + "-";
				store.hold(scheduleId, seat, mine);
				assertThat(store.confirm(scheduleId, seat, mine)).isTrue();

				CyclicBarrier barrier = new CyclicBarrier(3);
				Callable<Integer> unconfirm = () -> {
					barrier.await();
					return store.unconfirm(scheduleId, seat, mine);
				};
				Future<Integer> first = pool.submit(unconfirm);
				Future<Integer> second = pool.submit(unconfirm);
				Future<String> held = pool.submit(() -> {
					barrier.await();
					// 좌석이 풀릴 때까지 다시 잡는다. 실패한 requestId는 FAIL이 저장되므로 시도마다 새 requestId를 쓴다.
					for (int i = 0; i < 10_000; i++) {
						if (store.hold(scheduleId, seat, other + i)) {
							return other + i;
						}
					}
					return null;
				});

				assertThat(first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS)).isEqualTo(1);
				String winner = held.get(10, TimeUnit.SECONDS);
				assertThat(winner).isNotNull();
				assertThat(get(seatId)).isEqualTo("HELD:" + winner);
			}
		}
		finally {
			pool.shutdown();
		}
	}

	private void set(long seatId, String value) {
		redis.opsForValue().set(SeatKeys.seat(scheduleId, seatId), value);
	}

	private String get(long seatId) {
		return redis.opsForValue().get(SeatKeys.seat(scheduleId, seatId));
	}

}
