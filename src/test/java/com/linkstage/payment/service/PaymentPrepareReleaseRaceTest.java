package com.linkstage.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import java.util.List;
import java.util.concurrent.CompletableFuture;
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
import org.springframework.test.util.AopTestUtils;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.common.exception.ErrorMessage;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.payment.dto.PreparePaymentResponse;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.service.HoldLocker;
import com.linkstage.seat.service.SeatHoldService;

// 결제 준비와 좌석 풀기가 겹칠 때 풀린 선점에 READY 결제가 남지 않는지 확인한다.
// 순서를 고정하려고 결제 저장과 선점 잠금에 끼어들어 다른 스레드에서 좌석 풀기를 돌린다.
// 다른 스레드를 쓰는 이유: 같은 스레드면 좌석 풀기가 결제 저장 트랜잭션에 합쳐져 실제와 달라진다.
// 회원 2의 선점(req-2)과 READY 결제는 건드리면 안 되는 다른 데이터다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class PaymentPrepareReleaseRaceTest {

	static final long SCHEDULE_ID = 1L;

	@Autowired
	PaymentService paymentService;

	@Autowired
	SeatHoldService seatHoldService;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoSpyBean
	PaymentRecorder paymentRecorder;

	@MockitoSpyBean
	HoldLocker holdLocker;

	@BeforeEach
	void setUp() {
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1, 2);
		seatHoldService.hold(1L, SCHEDULE_ID, new HoldRequest("req-1", List.of(1L, 2L)));
		seatHoldService.hold(2L, SCHEDULE_ID, new HoldRequest("req-2", List.of(3L)));
		paymentService.prepare(2L, new PreparePaymentRequest("req-2"));
		assertThat(holdStatus("req-1")).isEqualTo("HOLDING");
		assertThat(paymentCount("req-1")).isZero();
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	@AfterEach
	void cleanUp() {
		redis.delete("queue_active:{" + SCHEDULE_ID + "}");
		redis.delete(redis.keys("schedule_seat:{" + SCHEDULE_ID + "}:*"));
		redis.delete(redis.keys("hold_request:{" + SCHEDULE_ID + "}:*"));
		jdbc.update("DELETE p FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE sh FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE FROM hold_group WHERE schedule_id = ?", SCHEDULE_ID);
	}

	// 결제 준비가 선점 확인과 결제 없음 확인을 지난 뒤, 저장하기 직전에 좌석 풀기가 끝난 경우.
	@Test
	void 저장_직전에_좌석_풀기가_끝나면_결제를_저장하지_않고_409다() {
		// paymentRecorder는 트랜잭션 프록시다. 안쪽 spy에 설정해야 save가 불릴 때 끼어든다.
		PaymentRecorder spy = AopTestUtils.getUltimateTargetObject(paymentRecorder);
		doAnswer(invocation -> {
			CompletableFuture.runAsync(() -> seatHoldService.release(1L, "req-1")).get(10, TimeUnit.SECONDS);
			return invocation.callRealMethod();
		}).when(spy).save(any());

		assertThatThrownBy(() -> paymentService.prepare(1L, new PreparePaymentRequest("req-1")))
			.isInstanceOfSatisfying(BusinessException.class, e -> {
				assertThat(e.getErrorCode()).isEqualTo(ErrorCode.HOLD_EXPIRED);
				assertThat(e.getMessage()).isEqualTo(ErrorMessage.HOLD_RELEASED);
			});

		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
		assertThat(paymentCount("req-1")).isZero();
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	// 결제 준비가 선점을 먼저 잠근 경우. 좌석 풀기는 잠금이 풀릴 때까지 기다렸다가 저장된 결제를 닫는다.
	@Test
	void 결제_준비가_먼저_잠그면_좌석_풀기는_기다렸다가_READY_결제를_닫는다() throws Exception {
		CompletableFuture<?>[] release = new CompletableFuture<?>[1];
		HoldLocker spy = AopTestUtils.getUltimateTargetObject(holdLocker);
		doAnswer(invocation -> {
			invocation.callRealMethod();
			release[0] = CompletableFuture.runAsync(() -> seatHoldService.release(1L, "req-1"));
			// 잠금을 쥔 채로 1초 기다린다. 그동안 좌석 풀기가 끝나지 않아야 잠금을 기다리는 것이다.
			Thread.sleep(1000);
			assertThat(release[0]).isNotDone();
			return null;
		}).when(spy).lockHolding(anyLong());

		PreparePaymentResponse response = paymentService.prepare(1L, new PreparePaymentRequest("req-1"));
		release[0].get(10, TimeUnit.SECONDS);

		assertThat(response.orderId()).isNotBlank();
		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
		assertThat(paymentStatus("req-1")).isEqualTo("CLOSED");
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	private String holdStatus(String requestId) {
		return jdbc.queryForObject("SELECT status FROM hold_group WHERE request_id = ?", String.class, requestId);
	}

	private long paymentCount(String requestId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM payment p JOIN hold_group g ON g.id = p.hold_group_id"
				+ " WHERE g.request_id = ?", Long.class, requestId);
	}

	private String paymentStatus(String requestId) {
		return jdbc.queryForObject(
				"SELECT p.status FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.request_id = ?",
				String.class, requestId);
	}

}
