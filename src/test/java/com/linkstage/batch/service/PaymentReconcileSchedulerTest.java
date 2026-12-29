package com.linkstage.batch.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.StringUtils;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.common.exception.ErrorMessage;
import com.linkstage.payment.client.TossErrorType;
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.client.TossPaymentException;
import com.linkstage.payment.dto.ConfirmPaymentRequest;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.payment.service.PaymentConfirmService;
import com.linkstage.payment.service.PaymentService;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.repository.SeatHoldStore;
import com.linkstage.seat.service.SeatHoldService;

// 대사 배치. 토스는 가짜(@MockitoBean)다. 테스트에서는 스케줄러가 스스로 돌지 않으므로 reconcileAll()을 직접 부른다.
// 시드의 1번 회차(좌석 1~20은 R석 110,000원)와 회원 1·2번으로 확인한다. 회원 1이 좌석 1·2를 잡고 결제를 준비한다.
// 회원 2의 선점(좌석 3)과 READY 결제는 방금 만들어서 배치가 건드리면 안 되는 다른 데이터다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class PaymentReconcileSchedulerTest {

	static final long SCHEDULE_ID = 1L;

	static final int AMOUNT = 110000 * 2;

	static final String CONFIRM_FAILED = "예매 확정 실패로 자동 취소";

	@Autowired
	PaymentReconcileScheduler scheduler;

	@Autowired
	PaymentConfirmService paymentConfirmService;

	@Autowired
	PaymentService paymentService;

	@Autowired
	SeatHoldService seatHoldService;

	@Autowired
	SeatHoldStore seatHoldStore;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoBean
	TossPaymentClient toss;

	String orderId;

	String otherOrderId;

	@BeforeEach
	void setUp() {
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1, 2);
		seatHoldService.hold(1L, SCHEDULE_ID, new HoldRequest("req-1", List.of(1L, 2L)));
		seatHoldService.hold(2L, SCHEDULE_ID, new HoldRequest("req-2", List.of(3L)));
		orderId = paymentService.prepare(1L, new PreparePaymentRequest("req-1")).orderId();
		otherOrderId = paymentService.prepare(2L, new PreparePaymentRequest("req-2")).orderId();
		given(toss.confirm(anyString(), anyString(), anyInt()))
			.willAnswer(inv -> tossPayment(inv.getArgument(0), inv.getArgument(1), "DONE", inv.getArgument(2)));

		assertThat(payment("req-1").get("status")).isEqualTo("READY");
		assertThat(payment("req-2").get("status")).isEqualTo("READY");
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

	// 토스 승인과 confirm.lua까지 끝나고 서버가 멈춘 경우다. 결제는 READY이고, 좌석은 시간 제한 없이 RESERVED다.
	@Test
	void 돈이_나갔는데_예매가_없으면_환불하고_그_좌석을_다시_팔_수_있다() {
		confirmSeatsOnly();
		makeOld("req-1");
		givenToss("DONE", AMOUNT);
		AtomicReference<Object> paymentAtCancel = new AtomicReference<>();
		willAnswer(inv -> {
			paymentAtCancel.set(payment("req-1").get("status"));
			return null;
		}).given(toss).cancel(anyString(), anyString());
		HoldRequest sameSeats = new HoldRequest("req-3", List.of(1L, 2L));
		assertThatThrownBy(() -> seatHoldService.hold(2L, SCHEDULE_ID, sameSeats)).isInstanceOfSatisfying(
				BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.SEAT_UNAVAILABLE));

		scheduler.reconcileAll();

		verify(toss, times(1)).cancel("pk-1", CONFIRM_FAILED);
		// 토스를 취소할 때 우리 DB에는 CANCELED가 이미 적혀 있다.
		assertThat(paymentAtCancel.get()).isEqualTo("CANCELED");
		assertCanceled("CONFIRM_FAILED");
		assertReconciled("req-1", "REFUNDED");
		assertHoldEnded();
		assertThat(seatHoldService.hold(2L, SCHEDULE_ID, new HoldRequest("req-4", List.of(1L, 2L))).seatIds())
			.containsExactly(1L, 2L);
		assertOtherUntouched();
	}

	// 토스 멱등키가 paymentKey라서, 처음과 다른 이유를 보내면 토스가 거절한다.
	@Test
	void 전에_환불이_실패한_결제는_그때_적은_이유로_다시_환불한다() {
		cancelInDb("pk-1", "HOLD_EXPIRED");
		makeOld("req-1");
		givenToss("DONE", AMOUNT);

		scheduler.reconcileAll();

		verify(toss, times(1)).cancel("pk-1", "좌석 만료로 자동 취소");
		assertCanceled("HOLD_EXPIRED");
		assertReconciled("req-1", "REFUNDED");
		assertHoldEnded();
	}

	// 서버가 CANCELED를 적지 못하면 사람이 직접 바꿀 수 있다. 이때 fail_reason은 비어 있다.
	@Test
	void 사람이_CANCELED로_바꿔_이유가_없는_결제도_환불한다() {
		cancelInDb(null, null);
		makeOld("req-1");
		givenToss("DONE", AMOUNT);

		scheduler.reconcileAll();

		verify(toss, times(1)).cancel("pk-1", CONFIRM_FAILED);
		assertReconciled("req-1", "REFUNDED");
	}

	@Test
	void 환불이_실패하면_좌석만_풀고_다음_배치가_다시_환불한다() {
		confirmSeatsOnly();
		makeOld("req-1");
		givenToss("DONE", AMOUNT);
		willThrow(new TossPaymentException(TossErrorType.UNKNOWN_RESULT, null, "read timed out", null))
			.willDoNothing()
			.given(toss)
			.cancel(anyString(), anyString());

		scheduler.reconcileAll();

		assertCanceled("CONFIRM_FAILED");
		assertNotReconciled("req-1");
		assertHoldEnded();

		scheduler.reconcileAll();

		verify(toss, times(2)).cancel("pk-1", CONFIRM_FAILED);
		assertReconciled("req-1", "REFUNDED");
	}

	// 결제 승인은 금액이 다르면 400으로 거절만 하고 환불하지 않는다. 그 돈은 배치가 환불한다.
	@Test
	void 토스_금액이_우리_금액과_달라도_예매가_없으면_환불하고_오류_로그를_남긴다(CapturedOutput output) {
		makeOld("req-1");
		givenToss("DONE", AMOUNT - 1);

		scheduler.reconcileAll();

		verify(toss, times(1)).cancel("pk-1", CONFIRM_FAILED);
		assertReconciled("req-1", "REFUNDED");
		assertThat(output).contains("토스 금액이 우리 금액과 다름").contains("orderId=" + orderId);
	}

	@Test
	void 일부만_환불된_결제에_예매가_없으면_남은_돈을_환불한다() {
		makeOld("req-1");
		givenToss("PARTIAL_CANCELED", AMOUNT, AMOUNT - 1000);

		scheduler.reconcileAll();

		verify(toss, times(1)).cancel("pk-1", CONFIRM_FAILED);
		assertCanceled("CONFIRM_FAILED");
		assertReconciled("req-1", "REFUNDED");
	}

	// 나눠서 모두 환불하면 토스 상태는 CANCELED가 아니라 PARTIAL_CANCELED로 남는다 (2026-12-27 샌드박스에서 확인).
	@Test
	void 나눠서_모두_환불된_결제는_또_환불하지_않고_취소로_적는다() {
		makeOld("req-1");
		givenToss("PARTIAL_CANCELED", AMOUNT, 0);

		scheduler.reconcileAll();

		verify(toss, never()).cancel(anyString(), anyString());
		assertCanceled("CONFIRM_FAILED");
		assertReconciled("req-1", "MATCHED");
		assertHoldEnded();
	}

	// 서버가 CANCELED를 적지 못한 결제를 사람이 토스에서 먼저 환불한 경우다. 좌석이 RESERVED라 같은 승인이 검증을 지난다.
	@Test
	void 사람이_먼저_환불한_결제는_취소로_적고_그_뒤의_승인을_토스_앞에서_막는다() {
		confirmSeatsOnly();
		makeOld("req-1");
		givenToss("CANCELED", AMOUNT);

		scheduler.reconcileAll();

		verify(toss, never()).cancel(anyString(), anyString());
		assertCanceled("CONFIRM_FAILED");
		assertReconciled("req-1", "MATCHED");
		assertHoldEnded();
		assertThatThrownBy(() -> confirmPayment()).isInstanceOf(BusinessException.class)
			.hasMessage(ErrorMessage.PAYMENT_ALREADY_CANCELED);
		verify(toss, never()).confirm(anyString(), anyString(), anyInt());
	}

	// 결제 승인이 되돌렸지만 Redis 오류로 RESERVED를 지우지 못한 경우다.
	@Test
	void 이미_환불이_끝난_결제는_맞음으로_적고_남은_RESERVED를_지운다() {
		confirmSeatsOnly();
		cancelInDb("pk-1", "HOLD_EXPIRED");
		makeOld("req-1");
		givenToss("CANCELED", AMOUNT);

		scheduler.reconcileAll();

		verify(toss, never()).cancel(anyString(), anyString());
		assertCanceled("HOLD_EXPIRED");
		assertReconciled("req-1", "MATCHED");
		assertHoldEnded();
	}

	// null은 토스에 이 주문의 결제가 없는 것이다 (결제창까지 가지 않음).
	@ParameterizedTest
	@NullSource
	@ValueSource(strings = { "READY", "IN_PROGRESS", "ABORTED", "EXPIRED" })
	void 돈이_나가지_않은_만료_결제는_선점과_함께_닫는다(String tossStatus) {
		makeOld("req-1");
		givenToss(tossStatus, AMOUNT);

		scheduler.reconcileAll();

		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(payment("req-1").get("status")).isEqualTo("CLOSED");
		assertThat(holdStatus("req-1")).isEqualTo("EXPIRED");
		assertReconciled("req-1", "MATCHED");
		assertOtherUntouched();
	}

	// 토스 결제창에서 인증만 하고 창을 닫은 경우다. 닫은 뒤에 승인을 부를 수 있으면 돈이 나간다.
	// 좌석이 아직 HELD라서, 닫지 않으면 승인이 검증을 지나 토스까지 간다.
	@Test
	void 인증만_하고_나간_결제를_닫으면_그_뒤의_승인은_토스에_가지_않는다() {
		makeOld("req-1");
		givenToss("IN_PROGRESS", AMOUNT);
		assertThat(seatValue(1)).isEqualTo("HELD:req-1");

		scheduler.reconcileAll();

		assertReconciled("req-1", "MATCHED");
		assertThatThrownBy(() -> confirmPayment()).isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.HOLD_EXPIRED));
		verify(toss, never()).confirm(anyString(), anyString(), anyInt());
	}

	// 결제 준비 뒤에 사용자가 좌석을 풀었다. 결제는 이미 CLOSED이고 선점은 RELEASED다.
	@Test
	void 좌석을_풀어_닫힌_결제는_맞음으로_적고_선점을_바꾸지_않는다() {
		releaseSeats();
		makeOld("req-1");
		givenToss(null, AMOUNT);

		scheduler.reconcileAll();

		verify(toss, times(1)).findByOrderId(orderId);
		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(payment("req-1").get("status")).isEqualTo("CLOSED");
		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
		assertReconciled("req-1", "MATCHED");
	}

	// 토스 승인 사이에 좌석이 풀리고, 이어진 환불까지 못 한 경우다.
	@Test
	void 좌석을_풀어_닫힌_결제라도_돈이_나갔으면_환불한다() {
		releaseSeats();
		makeOld("req-1");
		givenToss("DONE", AMOUNT);

		scheduler.reconcileAll();

		verify(toss, times(1)).cancel("pk-1", CONFIRM_FAILED);
		assertCanceled("CONFIRM_FAILED");
		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
		assertReconciled("req-1", "REFUNDED");
	}

	// CANCELED는 토스가 승인한 뒤에만 적는다. 한 주문에 토스 결제가 여러 개면 승인되지 않은 쪽이 올 수도 있다.
	@Test
	void 환불에_실패한_결제를_토스가_돈이_나가지_않았다고_하면_끝내지_않고_다시_본다(CapturedOutput output) {
		cancelInDb("pk-1", "CONFIRM_FAILED");
		makeOld("req-1");
		givenToss("EXPIRED", AMOUNT);

		scheduler.reconcileAll();

		assertNotReconciled("req-1");
		assertThat(output).contains("취소로 적힌 결제인데 토스에서 돈이 나가지 않음").contains("orderId=" + orderId);

		givenToss("DONE", AMOUNT);
		scheduler.reconcileAll();

		verify(toss, times(1)).cancel("pk-1", CONFIRM_FAILED);
		assertReconciled("req-1", "REFUNDED");
		assertHoldEnded();
	}

	@ParameterizedTest
	@ValueSource(strings = { "WAITING_FOR_DEPOSIT", "SOME_NEW_STATUS" })
	void 돈이_나갈지_아직_모르면_바꾸지_않고_다음_배치가_다시_본다(String tossStatus) {
		makeOld("req-1");
		givenToss(tossStatus, AMOUNT);

		scheduler.reconcileAll();
		scheduler.reconcileAll();

		verify(toss, times(2)).findByOrderId(orderId);
		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(payment("req-1").get("status")).isEqualTo("READY");
		assertThat(holdStatus("req-1")).isEqualTo("HOLDING");
		assertNotReconciled("req-1");
	}

	@Test
	void 정상_결제는_맞음으로_적고_한_번만_본다() {
		confirmPayment();
		makeOld("req-1");
		givenToss("DONE", AMOUNT);

		scheduler.reconcileAll();
		scheduler.reconcileAll();

		verify(toss, times(1)).findByOrderId(orderId);
		assertReservationKept();
		assertReconciled("req-1", "MATCHED");
		assertOtherUntouched();
	}

	@ParameterizedTest
	@ValueSource(strings = { "CANCELED", "PARTIAL_CANCELED" })
	void 토스에서_환불됐는데_예매가_있으면_예매를_바꾸지_않고_오류_로그를_한_번만_남긴다(String tossStatus, CapturedOutput output) {
		confirmPayment();
		makeOld("req-1");
		givenToss(tossStatus, AMOUNT);

		scheduler.reconcileAll();
		scheduler.reconcileAll();

		verify(toss, times(1)).findByOrderId(orderId);
		assertReservationKept();
		assertReconciled("req-1", "RESERVATION_REMAINS");
		assertThat(countOf(output, "예매가 남음, 확인 필요: orderId=" + orderId)).isEqualTo(1);
	}

	// 토스에서 금액이 같은 DONE일 때만 예매를 만들어서 우리 서버에서는 생기지 않는다. 생기면 원인을 고칠 때까지 배치마다 로그가 남는다.
	@ParameterizedTest
	@CsvSource(nullValues = "없음", value = { "없음, 220000", "EXPIRED, 220000", "IN_PROGRESS, 220000", "DONE, 219999" })
	void 예매가_있는데_돈이_나가지_않았거나_금액이_다르면_바꾸지_않고_배치마다_오류_로그만_남긴다(String tossStatus, int tossAmount,
			CapturedOutput output) {
		confirmPayment();
		makeOld("req-1");
		givenToss(tossStatus, tossAmount);

		scheduler.reconcileAll();
		scheduler.reconcileAll();

		assertReservationKept();
		assertNotReconciled("req-1");
		assertThat(countOf(output, "금액이 다름, 확인 필요: orderId=" + orderId)).isEqualTo(2);
	}

	@Test
	void 좌석을_잡은_지_15분이_안_된_결제는_보지_않는다() {
		setHeldAgo("req-1", Duration.ofMinutes(15).minusSeconds(10));

		scheduler.reconcileAll();

		verify(toss, never()).findByOrderId(anyString());
		assertNotReconciled("req-1");

		setHeldAgo("req-1", Duration.ofMinutes(15).plusSeconds(1));

		scheduler.reconcileAll();

		verify(toss, times(1)).findByOrderId(orderId);
		assertReconciled("req-1", "MATCHED");
	}

	@Test
	void 결제_하나의_조회가_실패해도_나머지_결제를_본다() {
		makeOld("req-1");
		makeOld("req-2");
		given(toss.findByOrderId(orderId))
			.willThrow(new TossPaymentException(TossErrorType.UNKNOWN_RESULT, null, "read timed out", null));

		scheduler.reconcileAll();

		verify(toss, times(1)).findByOrderId(orderId);
		assertThat(payment("req-1").get("status")).isEqualTo("READY");
		assertNotReconciled("req-1");
		assertThat(payment("req-2").get("status")).isEqualTo("CLOSED");
		assertReconciled("req-2", "MATCHED");
	}

	@Test
	void 한_번에_100건까지_오래된_결제부터_본다() {
		insertOldPayments(101);

		scheduler.reconcileAll();

		verify(toss, times(100)).findByOrderId(startsWith("old-"));
		assertThat(jdbc.queryForList("SELECT order_id FROM payment WHERE order_id LIKE 'old-%' AND reconciled_at IS NULL",
				String.class)).containsExactly("old-101");

		scheduler.reconcileAll();

		verify(toss, times(1)).findByOrderId("old-101");
		assertOtherUntouched();
	}

	private void confirmPayment() {
		paymentConfirmService.confirm(1L, new ConfirmPaymentRequest("pk-1", orderId, AMOUNT));
	}

	// confirm.lua만 돌린다. DB 확정 전에 서버가 멈춘 상태와 같다.
	private void confirmSeatsOnly() {
		assertThat(seatHoldStore.confirm(SCHEDULE_ID, List.of(1L, 2L), "req-1")).isTrue();
		assertThat(seatValue(1)).isEqualTo("RESERVED:req-1");
	}

	private void releaseSeats() {
		seatHoldService.release(1L, "req-1");
		assertThat(payment("req-1").get("status")).isEqualTo("CLOSED");
		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
	}

	private void cancelInDb(String paymentKey, String failReason) {
		assertThat(jdbc.update("UPDATE payment SET status = 'CANCELED', payment_key = ?, fail_reason = ?"
				+ " WHERE order_id = ?", paymentKey, failReason, orderId)).isEqualTo(1);
	}

	private void makeOld(String requestId) {
		setHeldAgo(requestId, Duration.ofMinutes(16));
	}

	// 좌석을 잡은 시각을 지금보다 ago만큼 앞으로 옮긴다. expires_at은 잡은 시각 + 선점 시간이다.
	private void setHeldAgo(String requestId, Duration ago) {
		assertThat(jdbc.update("UPDATE hold_group SET expires_at = ? WHERE request_id = ?",
				LocalDateTime.now().minus(ago).plus(SeatHoldStore.HOLD_TTL), requestId)).isEqualTo(1);
	}

	// status가 null이면 토스에 결제가 없다.
	private void givenToss(String status, int amount) {
		givenToss(status, amount, amount);
	}

	private void givenToss(String status, int amount, int balanceAmount) {
		given(toss.findByOrderId(orderId)).willReturn(status == null ? Optional.empty()
				: Optional.of(tossPayment("pk-1", orderId, status, amount, balanceAmount)));
	}

	private static TossPayment tossPayment(String paymentKey, String orderId, String status, int amount) {
		return tossPayment(paymentKey, orderId, status, amount, amount);
	}

	private static TossPayment tossPayment(String paymentKey, String orderId, String status, int amount,
			int balanceAmount) {
		return new TossPayment(paymentKey, orderId, status, amount, balanceAmount,
				OffsetDateTime.parse("2026-12-20T10:15:30+09:00"));
	}

	// order_id가 old-1, old-2, ...인 READY 결제를 순서대로 넣는다. 모두 15분이 지났다.
	private void insertOldPayments(int count) {
		LocalDateTime expiresAt = LocalDateTime.now().minusMinutes(6);
		for (int i = 1; i <= count; i++) {
			jdbc.update("INSERT INTO hold_group (request_id, member_id, schedule_id, status, requested_seat_count, expires_at)"
					+ " VALUES (?, 1, ?, 'HOLDING', 1, ?)", "old-" + i, SCHEDULE_ID, expiresAt);
		}
		jdbc.update("INSERT INTO seat_hold (hold_group_id, schedule_seat_id, status) SELECT g.id, ss.id, 'HELD'"
				+ " FROM hold_group g JOIN schedule_seat ss ON ss.schedule_id = g.schedule_id AND ss.seat_id = 10"
				+ " WHERE g.request_id LIKE 'old-%'");
		assertThat(jdbc.update("INSERT INTO payment (order_id, member_id, hold_group_id, amount, status)"
				+ " SELECT g.request_id, 1, g.id, 110000, 'READY' FROM hold_group g WHERE g.request_id LIKE 'old-%'"
				+ " ORDER BY g.id")).isEqualTo(count);
	}

	private void assertCanceled(String failReason) {
		Map<String, Object> payment = payment("req-1");
		assertThat(payment.get("status")).isEqualTo("CANCELED");
		assertThat(payment.get("payment_key")).isEqualTo("pk-1");
		assertThat(payment.get("fail_reason")).isEqualTo(failReason);
		assertThat(reservationCount()).isZero();
	}

	private void assertReconciled(String requestId, String result) {
		Map<String, Object> payment = payment(requestId);
		assertThat(payment.get("reconcile_result")).isEqualTo(result);
		assertThat((LocalDateTime) payment.get("reconciled_at")).isBetween(LocalDateTime.now().minusMinutes(1),
				LocalDateTime.now());
	}

	private void assertNotReconciled(String requestId) {
		Map<String, Object> payment = payment(requestId);
		assertThat(payment.get("reconcile_result")).isNull();
		assertThat(payment.get("reconciled_at")).isNull();
	}

	// 선점이 끝났고 RESERVED도 남지 않았다.
	private void assertHoldEnded() {
		assertThat(holdStatus("req-1")).isEqualTo("EXPIRED");
		assertThat(jdbc.queryForList("SELECT sh.status FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id"
				+ " WHERE g.request_id = 'req-1'", String.class)).containsExactly("EXPIRED", "EXPIRED");
		assertThat(seatValue(1)).isNotEqualTo("RESERVED:req-1");
		assertThat(seatValue(2)).isNotEqualTo("RESERVED:req-1");
	}

	private void assertReservationKept() {
		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(payment("req-1").get("status")).isEqualTo("APPROVED");
		assertThat(holdStatus("req-1")).isEqualTo("CONFIRMED");
		assertThat(jdbc.queryForList("SELECT status FROM reservation", String.class)).containsExactly("CONFIRMED",
				"CONFIRMED");
		assertThat(seatValue(1)).isEqualTo("RESERVED:req-1");
		assertThat(seatValue(2)).isEqualTo("RESERVED:req-1");
	}

	private void assertOtherUntouched() {
		verify(toss, never()).findByOrderId(otherOrderId);
		assertThat(payment("req-2").get("status")).isEqualTo("READY");
		assertNotReconciled("req-2");
		assertThat(holdStatus("req-2")).isEqualTo("HOLDING");
		assertThat(seatValue(3)).isEqualTo("HELD:req-2");
	}

	private static int countOf(CapturedOutput output, String text) {
		return StringUtils.countOccurrencesOf(output.getAll(), text);
	}

	private Map<String, Object> payment(String requestId) {
		return jdbc.queryForMap("SELECT p.status, p.payment_key, p.fail_reason, p.reconciled_at, p.reconcile_result"
				+ " FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.request_id = ?", requestId);
	}

	private String holdStatus(String requestId) {
		return jdbc.queryForObject("SELECT status FROM hold_group WHERE request_id = ?", String.class, requestId);
	}

	private String seatValue(long seatId) {
		return redis.opsForValue().get("schedule_seat:{" + SCHEDULE_ID + "}:" + seatId);
	}

	private long reservationCount() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM reservation", Long.class);
	}

}
