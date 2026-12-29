package com.linkstage.batch.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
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
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.payment.service.PaymentService;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.queue.repository.QueueStore;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.service.SeatHoldService;

// 대사 배치가 토스의 답을 기다리는 동안에도 1초마다 도는 대기열 배출이 멈추지 않는지 본다.
// 실제 앱처럼 예약 작업을 켠다. 켜 두면 다른 테스트의 줄까지 배출하므로, 끝나면 이 앱을 닫는다 (@DirtiesContext).
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "app.queue.scheduler-enabled=true")
@DirtiesContext
class PaymentReconcileSchedulingTest {

	static final long SCHEDULE_ID = 1L;

	@Autowired
	PaymentReconcileScheduler scheduler;

	// @Scheduled 메서드가 쓰는 스레드 풀. 크기는 application.yml의 spring.task.scheduling.pool.size다.
	@Autowired
	TaskScheduler taskScheduler;

	@Autowired
	SeatHoldService seatHoldService;

	@Autowired
	PaymentService paymentService;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoBean
	TossPaymentClient toss;

	@BeforeEach
	void setUp() {
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1);
		seatHoldService.hold(1L, SCHEDULE_ID, new HoldRequest("req-1", List.of(1L)));
		paymentService.prepare(1L, new PreparePaymentRequest("req-1"));
	}

	@AfterEach
	void cleanUp() {
		redis.delete(List.of(QueueStore.key(SCHEDULE_ID), QueueStore.activeKey(SCHEDULE_ID)));
		redis.delete(redis.keys("schedule_seat:{" + SCHEDULE_ID + "}:*"));
		redis.delete(redis.keys("hold_request:{" + SCHEDULE_ID + "}:*"));
		jdbc.update("DELETE p FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE sh FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE FROM hold_group WHERE schedule_id = ?", SCHEDULE_ID);
	}

	@Test
	void 배치가_토스를_기다리는_동안에도_대기열이_입장한다() throws Exception {
		CountDownLatch atToss = new CountDownLatch(1);
		CountDownLatch tossAnswers = new CountDownLatch(1);
		given(toss.findByOrderId(anyString())).willAnswer(inv -> {
			atToss.countDown();
			tossAnswers.await(30, TimeUnit.SECONDS);
			return Optional.empty();
		}).willReturn(Optional.empty());
		assertThat(jdbc.update("UPDATE hold_group SET expires_at = ? WHERE request_id = 'req-1'",
				LocalDateTime.now().minusMinutes(6))).isEqualTo(1);

		// 다음 5분을 기다리지 않고, 예약 작업이 쓰는 같은 스레드 풀에 배치를 바로 맡긴다.
		Future<?> batch = taskScheduler.schedule(scheduler::reconcileAll, Instant.now());
		try {
			assertThat(atToss.await(10, TimeUnit.SECONDS)).isTrue();
			redis.opsForZSet().add(QueueStore.key(SCHEDULE_ID), "2", System.currentTimeMillis());

			await().atMost(Duration.ofSeconds(5))
				.untilAsserted(() -> assertThat(redis.opsForZSet().score(QueueStore.activeKey(SCHEDULE_ID), "2")).isNotNull());
		}
		finally {
			tossAnswers.countDown();
		}
		batch.get(10, TimeUnit.SECONDS);
	}

}
