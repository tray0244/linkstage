package com.linkstage.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.dto.ConfirmPaymentRequest;
import com.linkstage.payment.dto.ConfirmPaymentResponse;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.repository.SeatHoldStore;
import com.linkstage.seat.service.SeatHoldService;

// 같은 결제 승인이 동시에 두 번 와도 확정은 한 번이고 예매 행이 겹치지 않는지 확인한다 (더블 클릭, 202 뒤 다시 누름).
// 둘 중 하나의 DB 확정이 실패해도 환불과 예매가 함께 남지 않는지도 확인한다.
// 토스는 모의 결제(@MockitoBean)다. 순서를 고정하려고 토스 응답과 DB 확정에 끼어든다.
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

	@MockitoSpyBean
	SeatHoldStore seatHoldStore;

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
				assertThat(seatValue(1)).isEqualTo("RESERVED:req-1");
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

	// 두 요청이 모두 confirm.lua까지 끝냈다. 먼저 온 요청의 DB 확정이 실패하기 전에 뒤 요청이 예매를 확정한다.
	// 이때 먼저 온 요청이 토스를 취소하면, 환불했는데 예매가 남는다.
	@Test
	void DB_확정이_실패했어도_같은_승인이_먼저_확정했으면_취소하지_않고_둘_다_같은_200이다() throws Exception {
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> tossDone());
		AtomicInteger calls = new AtomicInteger();
		AtomicReference<ConfirmPaymentResponse> later = new AtomicReference<>();
		PaymentConfirmRecorder spy = AopTestUtils.getUltimateTargetObject(paymentConfirmRecorder);
		doAnswer(invocation -> {
			if (calls.incrementAndGet() == 1) {
				later.set(CompletableFuture.supplyAsync(() -> paymentConfirmService.confirm(1L, request))
					.get(10, TimeUnit.SECONDS));
				throw new IllegalStateException("테스트가 만든 DB 확정 실패");
			}
			return invocation.callRealMethod();
		}).when(spy).confirm(any(), any(), anyString(), any());

		ConfirmPaymentResponse first = paymentConfirmService.confirm(1L, request);

		assertThat(calls.get()).isEqualTo(2);
		assertThat(first).isEqualTo(later.get());
		assertConfirmedOnce();
		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(seatValue(1)).isEqualTo("RESERVED:req-1");
		assertThat(seatValue(2)).isEqualTo("RESERVED:req-1");
	}

	// 두 요청이 모두 confirm.lua까지 끝냈다. 먼저 온 요청이 DB 확정에 실패해 되돌린 다음에 뒤 요청이 DB 확정을 한다.
	// 뒤 요청의 DB 확정이 성공하면, 환불했는데 예매가 남는다.
	@Test
	void 먼저_온_승인이_되돌렸으면_뒤_승인의_DB_확정도_실패하고_취소는_한_번이다() throws Exception {
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> tossDone());
		CountDownLatch laterAtConfirm = new CountDownLatch(1);
		CountDownLatch firstEnded = new CountDownLatch(1);
		AtomicInteger calls = new AtomicInteger();
		AtomicReference<CompletableFuture<ConfirmPaymentResponse>> later = new AtomicReference<>();
		PaymentConfirmRecorder spy = AopTestUtils.getUltimateTargetObject(paymentConfirmRecorder);
		doAnswer(invocation -> {
			if (calls.incrementAndGet() == 1) {
				later.set(CompletableFuture.supplyAsync(() -> paymentConfirmService.confirm(1L, request)));
				assertThat(laterAtConfirm.await(10, TimeUnit.SECONDS)).isTrue();
				throw new IllegalStateException("테스트가 만든 DB 확정 실패");
			}
			laterAtConfirm.countDown();
			assertThat(firstEnded.await(10, TimeUnit.SECONDS)).isTrue();
			return invocation.callRealMethod();
		}).when(spy).confirm(any(), any(), anyString(), any());

		assertThatThrownBy(() -> paymentConfirmService.confirm(1L, request))
			.isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
				.isEqualTo(ErrorCode.HOLD_EXPIRED))
			.hasMessage("예매를 확정하지 못해 결제를 취소했습니다.");
		firstEnded.countDown();
		assertThatThrownBy(() -> later.get().get(10, TimeUnit.SECONDS)).cause()
			.isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode())
				.isEqualTo(ErrorCode.HOLD_EXPIRED))
			.hasMessage("예매를 확정하지 못한 결제입니다. 좌석을 다시 골라 주세요.");

		assertThat(calls.get()).isEqualTo(2);
		assertCanceledOnce("HOLDING");
	}

	// 먼저 온 요청은 confirm.lua에서 Redis 오류가 나 되돌린다. 좌석이 아직 HELD라서 지울 RESERVED가 없다.
	// 그다음에 뒤 요청의 confirm.lua가 성공한다. 이 RESERVED가 남으면, 예매가 없는 좌석을 계속 팔 수 없다.
	@Test
	void 먼저_온_승인이_되돌린_뒤에_뒤_승인의_confirm_lua가_성공해도_RESERVED가_남지_않는다() throws Exception {
		CountDownLatch laterAtToss = new CountDownLatch(1);
		CountDownLatch firstEnded = new CountDownLatch(1);
		AtomicInteger tossCalls = new AtomicInteger();
		AtomicReference<CompletableFuture<ConfirmPaymentResponse>> later = new AtomicReference<>();
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> {
			if (tossCalls.incrementAndGet() == 1) {
				later.set(CompletableFuture.supplyAsync(() -> paymentConfirmService.confirm(1L, request)));
				assertThat(laterAtToss.await(10, TimeUnit.SECONDS)).isTrue();
			}
			else {
				laterAtToss.countDown();
				assertThat(firstEnded.await(10, TimeUnit.SECONDS)).isTrue();
			}
			return tossDone();
		});
		// 첫 호출(먼저 온 요청)만 오류를 낸다. 뒤 요청은 진짜 confirm.lua를 부른다.
		doThrow(new RedisConnectionFailureException("테스트가 만든 Redis 오류")).doCallRealMethod()
			.when(seatHoldStore)
			.confirm(anyLong(), anyList(), anyString());
		AtomicReference<String> seatAtDbConfirm = new AtomicReference<>();
		PaymentConfirmRecorder spy = AopTestUtils.getUltimateTargetObject(paymentConfirmRecorder);
		doAnswer(invocation -> {
			seatAtDbConfirm.set(seatValue(1));
			return invocation.callRealMethod();
		}).when(spy).confirm(any(), any(), anyString(), any());

		assertThatThrownBy(() -> paymentConfirmService.confirm(1L, request)).isInstanceOf(BusinessException.class)
			.hasMessage("예매를 확정하지 못해 결제를 취소했습니다.");
		assertThat(seatValue(1)).isEqualTo("HELD:req-1");
		firstEnded.countDown();
		assertThatThrownBy(() -> later.get().get(10, TimeUnit.SECONDS)).cause()
			.isInstanceOf(BusinessException.class)
			.hasMessage("예매를 확정하지 못한 결제입니다. 좌석을 다시 골라 주세요.");

		assertThat(seatAtDbConfirm.get()).isEqualTo("RESERVED:req-1");
		assertCanceledOnce("HOLDING");
	}

	// 승인이 confirm.lua를 끝낸 바로 뒤에 같은 사용자가 좌석을 푼 경우. 선점이 HOLDING이 아니라서 DB 확정이 실패한다.
	@Test
	void confirm_lua_뒤에_좌석을_풀면_예매를_만들지_않고_결제를_취소한다() {
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> tossDone());
		PaymentConfirmRecorder spy = AopTestUtils.getUltimateTargetObject(paymentConfirmRecorder);
		doAnswer(invocation -> {
			assertThat(seatValue(1)).isEqualTo("RESERVED:req-1");
			CompletableFuture.runAsync(() -> seatHoldService.release(1L, "req-1")).get(10, TimeUnit.SECONDS);
			assertThat(paymentStatus("req-1")).isEqualTo("CLOSED");
			return invocation.callRealMethod();
		}).when(spy).confirm(any(), any(), anyString(), any());

		assertThatThrownBy(() -> paymentConfirmService.confirm(1L, request)).isInstanceOf(BusinessException.class)
			.hasMessage("예매를 확정하지 못해 결제를 취소했습니다.");

		assertCanceledOnce("EXPIRED");
	}

	private void assertCanceledOnce(String holdStatus) {
		verify(toss, times(1)).cancel("pk-1", "예매 확정 실패로 자동 취소");
		assertThat(paymentStatus("req-1")).isEqualTo("CANCELED");
		assertThat(holdStatus("req-1")).isEqualTo(holdStatus);
		assertThat(reservationCount()).isZero();
		assertThat(seatValue(1)).isNull();
		assertThat(seatValue(2)).isNull();
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
		assertThat(seatValue(3)).isEqualTo("HELD:req-2");
	}

	private void assertConfirmedOnce() {
		assertThat(paymentStatus("req-1")).isEqualTo("APPROVED");
		assertThat(holdStatus("req-1")).isEqualTo("CONFIRMED");
		assertThat(reservationCount()).isEqualTo(2);
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	private TossPayment tossDone() {
		return new TossPayment("pk-1", request.orderId(), "DONE", AMOUNT, AMOUNT,
				OffsetDateTime.parse("2026-12-20T10:15:30+09:00"));
	}

	private String seatValue(long seatId) {
		return redis.opsForValue().get("schedule_seat:{" + SCHEDULE_ID + "}:" + seatId);
	}

	private String holdStatus(String requestId) {
		return jdbc.queryForObject("SELECT status FROM hold_group WHERE request_id = ?", String.class, requestId);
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
