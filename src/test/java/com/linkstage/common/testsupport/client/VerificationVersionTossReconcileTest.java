package com.linkstage.common.testsupport.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.batch.service.PaymentReconcileScheduler;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.dto.ConfirmPaymentRequest;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.payment.dto.PreparePaymentResponse;
import com.linkstage.payment.service.PaymentConfirmService;
import com.linkstage.payment.service.PaymentService;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.service.SeatHoldService;

// 가짜 토스를 켠 앱에서 예매하고 대사 배치를 돌린다. 설정이 다르므로 Spring이 앱을 한 번 더 띄운다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "toss.verification-version=true")
class VerificationVersionTossReconcileTest {

	static final long SCHEDULE_ID = 1L;

	@Autowired
	TossPaymentClient toss;

	@Autowired
	SeatHoldService seatHoldService;

	@Autowired
	PaymentService paymentService;

	@Autowired
	PaymentConfirmService paymentConfirmService;

	@Autowired
	PaymentReconcileScheduler scheduler;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@BeforeEach
	void setUp() {
		assertThat(toss).isInstanceOf(VerificationVersionTossClient.class);
		assertThat(count("SELECT COUNT(*) FROM payment")).isZero();
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1, 2);
	}

	@AfterEach
	void cleanUp() {
		redis.delete("queue_active:{" + SCHEDULE_ID + "}");
		redis.delete(redis.keys("schedule_seat:{" + SCHEDULE_ID + "}:*"));
		redis.delete(redis.keys("hold_request:{" + SCHEDULE_ID + "}:*"));
		jdbc.update("DELETE FROM reservation");
		jdbc.update("DELETE FROM payment");
		jdbc.update("DELETE FROM seat_hold");
		jdbc.update("DELETE FROM hold_group");
		jdbc.update("UPDATE schedule_seat SET status = 'AVAILABLE' WHERE schedule_id = ?", SCHEDULE_ID);
	}

	// 회원 2는 결제 준비만 하고 나갔다. 배치가 실제로 돌았는지는 이 결제가 닫히는 것으로 안다.
	@Test
	void 가짜_토스를_켠_동안_대사_배치가_돌아도_정상_예매를_환불하지_않는다() {
		PreparePaymentResponse paid = prepare(1, 1);
		PreparePaymentResponse left = prepare(2, 2);
		paymentConfirmService.confirm(1L, new ConfirmPaymentRequest("vv-1", paid.orderId(), paid.amount()));
		assertThat(paymentOf(paid)).containsEntry("status", "APPROVED").containsEntry("reconcile_result", null);
		// 좌석을 잡은 지 15분이 지난 상태로 만든다.
		assertThat(jdbc.update("UPDATE hold_group SET expires_at = ?", LocalDateTime.now().minusMinutes(6))).isEqualTo(2);

		scheduler.reconcileAll();

		assertThat(paymentOf(paid)).containsEntry("status", "APPROVED").containsEntry("reconcile_result", "MATCHED");
		assertThat(paymentOf(left)).containsEntry("status", "CLOSED").containsEntry("reconcile_result", "MATCHED");
		assertThat(count("SELECT COUNT(*) FROM reservation WHERE status = 'CONFIRMED'")).isEqualTo(1);
		assertThat(redis.opsForValue().get("schedule_seat:{" + SCHEDULE_ID + "}:1")).isEqualTo("RESERVED:req-1");
		assertThat(toss.findByOrderId(paid.orderId())).get().satisfies(payment -> {
			assertThat(payment.status()).isEqualTo("DONE");
			assertThat(payment.totalAmount()).isEqualTo(paid.amount());
		});
	}

	private PreparePaymentResponse prepare(long memberId, long seatId) {
		String requestId = "req-" + memberId;
		seatHoldService.hold(memberId, SCHEDULE_ID, new HoldRequest(requestId, List.of(seatId)));
		return paymentService.prepare(memberId, new PreparePaymentRequest(requestId));
	}

	private Map<String, Object> paymentOf(PreparePaymentResponse prepared) {
		return jdbc.queryForMap("SELECT status, reconcile_result FROM payment WHERE order_id = ?", prepared.orderId());
	}

	private long count(String sql) {
		return jdbc.queryForObject(sql, Long.class);
	}

}
