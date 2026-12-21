package com.linkstage.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.dto.ConfirmPaymentRequest;
import com.linkstage.payment.dto.ConfirmPaymentResponse;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.service.SeatHoldService;

// 같은 결제 승인이 동시에 두 번 와도 확정은 한 번이고 예매 행이 겹치지 않는지 확인한다 (더블 클릭, 202 뒤 다시 누름).
// 토스는 가짜(@MockitoBean)다. 순서를 고정하려고 토스 응답과 DB 확정에 끼어든다.
// 회원 2의 선점(좌석 3)과 READY 결제는 건드리면 안 되는 다른 데이터다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class PaymentConfirmConcurrencyTest {

	static final long SCHEDULE_ID = 1L;

	static final int AMOUNT = 110000 * 2;

	@Autowired
	PaymentConfirmService paymentConfirmService;

	@Autowired
	PaymentService paymentService;

	@Autowired
	SeatHoldService seatHoldService;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoBean
	TossPaymentClient toss;

	@MockitoSpyBean
	PaymentConfirmRecorder paymentConfirmRecorder;

	ConfirmPaymentRequest request;

	@BeforeEach
	void setUp() {
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1, 2);
		seatHoldService.hold(1L, SCHEDULE_ID, new HoldRequest("req-1", List.of(1L, 2L)));
		seatHoldService.hold(2L, SCHEDULE_ID, new HoldRequest("req-2", List.of(3L)));
		String orderId = paymentService.prepare(1L, new PreparePaymentRequest("req-1")).orderId();
		paymentService.prepare(2L, new PreparePaymentRequest("req-2"));
		request = new ConfirmPaymentRequest("pk-1", orderId, AMOUNT);

		assertThat(paymentStatus("req-1")).isEqualTo("READY");
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
		assertThat(reservationCount()).isZero();
	}

	@AfterEach
	void cleanUp() {
		redis.delete("queue_active:{" + SCHEDULE_ID + "}");
		redis.delete(redis.keys("schedule_seat:{" + SCHEDULE_ID + "}:*"));
		redis.delete(redis.keys("hold_request:{" + SCHEDULE_ID + "}:*"));
		jdbc.update("DELETE r FROM reservation r JOIN hold_group g ON g.id = r.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE p FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE sh FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE FROM hold_group WHERE schedule_id = ?", SCHEDULE_ID);
		jdbc.update("UPDATE schedule_seat SET status = 'AVAILABLE' WHERE schedule_id = ?", SCHEDULE_ID);
	}

	// 두 요청이 모두 검증을 지나 토스에서 만난다. 둘 다 confirm.lua까지 성공하고, DB 확정에서 하나만 선점을 바꾼다.
	// 다른 하나는 HOLDING이 아닌 것을 보고 결제를 다시 읽어 같은 200을 준다.
	@Test
	void 같은_승인이_동시에_두_번_와도_확정은_한_번이고_둘_다_같은_200이다() throws Exception {
		CyclicBarrier bothAtToss = new CyclicBarrier(2);
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> {
			bothAtToss.await(10, TimeUnit.SECONDS);
			return tossDone();
		});

		CompletableFuture<ConfirmPaymentResponse> first = CompletableFuture
			.supplyAsync(() -> paymentConfirmService.confirm(1L, request));
		CompletableFuture<ConfirmPaymentResponse> second = CompletableFuture
			.supplyAsync(() -> paymentConfirmService.confirm(1L, request));

		assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(second.get(20, TimeUnit.SECONDS));
		assertConfirmedOnce();
	}

	// 먼저 온 요청이 confirm.lua를 끝내고 DB 확정 직전일 때 같은 요청이 온 경우.
	// 좌석이 RESERVED:req-1이라도 뒤 요청이 선점을 만료로 적으면 안 된다. 적으면 먼저 온 요청의 확정이 실패한다.
	@Test
	void 먼저_온_승인이_confirm_lua를_끝낸_뒤_같은_승인이_와도_만료로_적지_않고_둘_다_같은_200이다() throws Exception {
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> tossDone());
		AtomicInteger calls = new AtomicInteger();
		ConfirmPaymentResponse[] later = new ConfirmPaymentResponse[1];
		// paymentConfirmRecorder는 트랜잭션 프록시다. 안쪽 spy에 설정해야 confirm이 불릴 때 끼어든다.
		PaymentConfirmRecorder spy = AopTestUtils.getUltimateTargetObject(paymentConfirmRecorder);
		doAnswer(invocation -> {
			if (calls.incrementAndGet() == 1) {
				assertThat(redis.opsForValue().get("schedule_seat:{" + SCHEDULE_ID + "}:1")).isEqualTo("RESERVED:req-1");
				// 다른 스레드: 같은 스레드면 뒤 요청이 이 트랜잭션에 합쳐져 실제와 달라진다.
				later[0] = CompletableFuture.supplyAsync(() -> paymentConfirmService.confirm(1L, request))
					.get(10, TimeUnit.SECONDS);
			}
			return invocation.callRealMethod();
		}).when(spy).confirm(any(), any(), anyString(), any());

		ConfirmPaymentResponse first = paymentConfirmService.confirm(1L, request);

		assertThat(calls.get()).isEqualTo(2);
		assertThat(first).isEqualTo(later[0]);
		assertConfirmedOnce();
	}

	private void assertConfirmedOnce() {
		assertThat(paymentStatus("req-1")).isEqualTo("APPROVED");
		assertThat(jdbc.queryForObject("SELECT status FROM hold_group WHERE request_id = 'req-1'", String.class))
			.isEqualTo("CONFIRMED");
		assertThat(reservationCount()).isEqualTo(2);
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	private TossPayment tossDone() {
		return new TossPayment("pk-1", request.orderId(), "DONE", AMOUNT, OffsetDateTime.parse("2026-12-20T10:15:30+09:00"));
	}

	private String paymentStatus(String requestId) {
		return jdbc.queryForObject(
				"SELECT p.status FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.request_id = ?",
				String.class, requestId);
	}

	private long reservationCount() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM reservation r JOIN hold_group g ON g.id = r.hold_group_id"
				+ " WHERE g.schedule_id = ?", Long.class, SCHEDULE_ID);
	}

}
