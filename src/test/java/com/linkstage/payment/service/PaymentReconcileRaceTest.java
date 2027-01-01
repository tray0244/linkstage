package com.linkstage.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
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
import com.linkstage.batch.service.PaymentReconcileScheduler;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorMessage;
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.dto.ConfirmPaymentRequest;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.service.SeatHoldService;

// 대사 배치와 결제 승인이 겹쳐도, 환불된 결제에 예매가 남지 않고 예매가 된 좌석이 풀리지 않는지 확인한다.
// 언제 겹치나: confirm.lua 뒤에 서버가 멈추면 좌석이 시간 제한 없이 RESERVED로 남는다. 그래서 15분이 지난 뒤에도 같은 승인을 다시 부를 수 있다.
// 순서를 고정하려고 DB 쓰기 직전에 끼어들어 다른 스레드에서 상대를 끝까지 돌린다. 토스는 모의 결제(@MockitoBean)다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class PaymentReconcileRaceTest {

	static final long SCHEDULE_ID = 1L;

	static final int AMOUNT = 110000 * 2;

	@Autowired
	PaymentReconcileScheduler scheduler;

	@Autowired
	PaymentConfirmService paymentConfirmService;

	@Autowired
	PaymentService paymentService;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoBean
	TossPaymentClient toss;

	@MockitoSpyBean
	PaymentConfirmRecorder paymentConfirmRecorder;

	@MockitoSpyBean
	PaymentRecorder paymentRecorder;

	@MockitoSpyBean
	SeatHoldService seatHoldService;

	ConfirmPaymentRequest request;

	@BeforeEach
	void setUp() {
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1);
		seatHoldService.hold(1L, SCHEDULE_ID, new HoldRequest("req-1", List.of(1L, 2L)));
		String orderId = paymentService.prepare(1L, new PreparePaymentRequest("req-1")).orderId();
		request = new ConfirmPaymentRequest("pk-1", orderId, AMOUNT);
		given(toss.confirm(anyString(), anyString(), anyInt())).willReturn(tossPayment("DONE"));
		assertThat(jdbc.update("UPDATE hold_group SET expires_at = ? WHERE request_id = 'req-1'",
				LocalDateTime.now().minusMinutes(6))).isEqualTo(1);

		assertThat(paymentStatus()).isEqualTo("READY");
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

	// 승인이 confirm.lua를 끝내고 DB 확정을 하기 직전에, 배치가 환불을 끝낸 경우.
	@Test
	void 배치가_먼저_환불하면_승인은_예매를_만들지_못하고_409다() {
		given(toss.findByOrderId(request.orderId())).willReturn(Optional.of(tossPayment("DONE")));
		AtomicInteger calls = new AtomicInteger();
		// paymentConfirmRecorder는 트랜잭션 프록시다. 안쪽 spy에 설정해야 confirm이 불릴 때 끼어든다.
		PaymentConfirmRecorder spy = AopTestUtils.getUltimateTargetObject(paymentConfirmRecorder);
		doAnswer(invocation -> {
			calls.incrementAndGet();
			assertThat(seatValue(1)).isEqualTo("RESERVED:req-1");
			inOtherThread(scheduler::reconcileAll);
			return invocation.callRealMethod();
		}).when(spy).confirm(any(), any(), anyString(), any());

		assertThatThrownBy(() -> paymentConfirmService.confirm(1L, request)).isInstanceOf(BusinessException.class)
			.hasMessage(ErrorMessage.PAYMENT_ALREADY_CANCELED);

		assertThat(calls.get()).isEqualTo(1);
		verify(toss, times(1)).cancel("pk-1", "예매 확정 실패로 자동 취소");
		assertThat(paymentStatus()).isEqualTo("CANCELED");
		assertThat(reconcileResult()).isEqualTo("REFUNDED");
		assertThat(reservationCount()).isZero();
		assertThat(seatValue(1)).isNull();
		assertThat(seatValue(2)).isNull();
	}

	// 배치가 예매가 없는 것을 본 뒤 CANCELED로 적기 직전에, 승인이 예매를 확정한 경우.
	@Test
	void 승인이_먼저_예매를_확정하면_배치는_환불하지_않고_다음_배치가_맞음으로_적는다() {
		given(toss.findByOrderId(request.orderId())).willReturn(Optional.of(tossPayment("DONE")));
		AtomicInteger calls = new AtomicInteger();
		PaymentRecorder spy = AopTestUtils.getUltimateTargetObject(paymentRecorder);
		doAnswer(invocation -> {
			calls.incrementAndGet();
			inOtherThread(() -> paymentConfirmService.confirm(1L, request));
			return invocation.callRealMethod();
		}).when(spy).markCanceled(anyLong(), anyString(), any());

		scheduler.reconcileAll();

		assertThat(calls.get()).isEqualTo(1);
		assertReservationKeptAndNextRunMatches();
	}

	// 배치가 토스에서 돈이 나가지 않은 것을 본 뒤 선점을 만료로 적기 직전에, 승인이 예매를 확정한 경우.
	// 이때 RESERVED를 지우면 이미 팔린 좌석을 다른 사람이 또 잡을 수 있다.
	@Test
	void 돈이_나가지_않은_결제를_닫기_직전에_예매가_확정되면_예매와_좌석을_그대로_둔다() {
		given(toss.findByOrderId(request.orderId())).willReturn(Optional.empty())
			.willReturn(Optional.of(tossPayment("DONE")));
		AtomicInteger calls = new AtomicInteger();
		doAnswer(invocation -> {
			calls.incrementAndGet();
			inOtherThread(() -> paymentConfirmService.confirm(1L, request));
			return invocation.callRealMethod();
		}).when(seatHoldService).expireUnreserved(anyLong());

		scheduler.reconcileAll();

		assertThat(calls.get()).isEqualTo(1);
		assertReservationKeptAndNextRunMatches();
	}

	private void assertReservationKeptAndNextRunMatches() {
		assertReservationKept();
		assertThat(reconcileResult()).isNull();

		scheduler.reconcileAll();

		assertReservationKept();
		assertThat(reconcileResult()).isEqualTo("MATCHED");
	}

	private void assertReservationKept() {
		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(paymentStatus()).isEqualTo("APPROVED");
		assertThat(reservationCount()).isEqualTo(2);
		assertThat(seatValue(1)).isEqualTo("RESERVED:req-1");
		assertThat(seatValue(2)).isEqualTo("RESERVED:req-1");
	}

	// 다른 스레드를 쓰는 이유: 같은 스레드면 끼어든 자리의 트랜잭션에 합쳐져 실제와 달라진다.
	private static void inOtherThread(Runnable task) throws Exception {
		CompletableFuture.runAsync(task).get(10, TimeUnit.SECONDS);
	}

	private TossPayment tossPayment(String status) {
		return new TossPayment("pk-1", request.orderId(), status, AMOUNT, AMOUNT,
				OffsetDateTime.parse("2026-12-20T10:15:30+09:00"));
	}

	private String seatValue(long seatId) {
		return redis.opsForValue().get("schedule_seat:{" + SCHEDULE_ID + "}:" + seatId);
	}

	private String paymentStatus() {
		return jdbc.queryForObject("SELECT status FROM payment WHERE order_id = ?", String.class, request.orderId());
	}

	private String reconcileResult() {
		return jdbc.queryForObject("SELECT reconcile_result FROM payment WHERE order_id = ?", String.class,
				request.orderId());
	}

	private long reservationCount() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM reservation", Long.class);
	}

}
