package com.linkstage.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.batch.service.PaymentReconcileScheduler;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.payment.client.TossErrorType;
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.client.TossPaymentException;
import com.linkstage.payment.dto.ConfirmPaymentRequest;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.payment.dto.PreparePaymentResponse;
import com.linkstage.payment.entity.Payment;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;
import com.linkstage.seat.service.SeatHoldService;

// 장애를 섞은 결제 100건에서, 돈과 예매가 어긋난 결제를 대사 배치가 0건으로 만드는지 센다.
// MySQL과 Redis는 진짜고 토스만 모의 결제(MockToss)다. 그래서 이 건수는 진짜 토스에서 나온 것이 아니다.
// 시드의 1·2번 회차에서 좌석 50개씩, 결제 하나에 좌석 하나를 쓴다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class PaymentReconcileFaultTest {

	private static final int PAYMENTS = 100;

	private static final int SEATS_PER_SCHEDULE = 50;

	private static final MockToss TOSS = new MockToss();

	@Autowired
	PaymentReconcileScheduler scheduler;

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

	@TestBean
	TossPaymentClient toss;

	@MockitoSpyBean
	PaymentConfirmRecorder paymentConfirmRecorder;

	// 주문 번호마다 어떤 일을 겪게 할지
	Map<String, Scenario> scenarios = new LinkedHashMap<>();

	static TossPaymentClient toss() {
		return TOSS;
	}

	@BeforeEach
	void setUp() {
		TOSS.clear();
		// paymentConfirmRecorder는 트랜잭션 프록시다. 안쪽 spy에 설정해야 confirm이 불릴 때 끼어든다.
		PaymentConfirmRecorder spy = AopTestUtils.getUltimateTargetObject(paymentConfirmRecorder);
		doAnswer(invocation -> {
			Payment payment = invocation.getArgument(0);
			return switch (scenarios.get(payment.getOrderId())) {
				case SERVER_STOPPED -> throw new ServerStopped();
				case SAVE_AND_REFUND_FAILED -> throw new IllegalStateException("테스트가 만든 예매 저장 실패");
				default -> invocation.callRealMethod();
			};
		}).when(spy).confirm(any(), any(), anyString(), any());

		assertThat(count("SELECT COUNT(*) FROM payment")).isZero();
		assertThat(count("SELECT COUNT(*) FROM reservation")).isZero();
	}

	@AfterEach
	void cleanUp() {
		for (long scheduleId : List.of(1L, 2L)) {
			redis.delete("queue_active:{" + scheduleId + "}");
			redis.delete(redis.keys("schedule_seat:{" + scheduleId + "}:*"));
			redis.delete(redis.keys("hold_request:{" + scheduleId + "}:*"));
		}
		jdbc.update("DELETE FROM reservation");
		jdbc.update("DELETE FROM payment");
		jdbc.update("DELETE FROM seat_hold");
		jdbc.update("DELETE FROM hold_group");
		jdbc.update("UPDATE schedule_seat SET status = 'AVAILABLE'");
	}

	@Test
	void 장애로_돈과_예매가_어긋난_결제_30건이_대사_배치_뒤에_0건이_된다() {
		for (int i = 0; i < PAYMENTS; i++) {
			pay(i);
		}
		passFifteenMinutes();

		// 배치를 돌리기 전: 장애가 난 30건은 돈만 나가고 예매가 없다.
		assertThat(countByScenario(scenarios.keySet())).isEqualTo(Map.of(Scenario.PAID, 60L, Scenario.LEFT, 10L,
				Scenario.NO_ANSWER, 10L, Scenario.SERVER_STOPPED, 10L, Scenario.SAVE_AND_REFUND_FAILED, 10L));
		assertThat(countByScenario(mismatched())).isEqualTo(Map.of(Scenario.NO_ANSWER, 10L, Scenario.SERVER_STOPPED, 10L,
				Scenario.SAVE_AND_REFUND_FAILED, 10L));

		// 첫 배치: 5건은 토스가 환불을 또 실패해 남는다.
		scheduler.reconcileAll();
		assertThat(countByScenario(mismatched())).isEqualTo(Map.of(Scenario.SAVE_AND_REFUND_FAILED, 5L));

		// 두 번째 배치: 남은 5건도 환불한다.
		scheduler.reconcileAll();
		assertThat(mismatched()).isEmpty();

		// 환불은 어긋난 30건에 한 번씩만 했다. 정상 결제 60건은 예매와 좌석이 그대로다.
		assertThat(TOSS.refunds).hasSize(30);
		assertThat(countByScenario(new HashSet<>(TOSS.refunds))).doesNotContainKey(Scenario.PAID)
			.containsEntry(Scenario.NO_ANSWER, 10L)
			.containsEntry(Scenario.SERVER_STOPPED, 10L)
			.containsEntry(Scenario.SAVE_AND_REFUND_FAILED, 10L);
		assertThat(count("SELECT COUNT(*) FROM reservation WHERE status = 'CONFIRMED'")).isEqualTo(60);
		assertThat(count("SELECT COUNT(*) FROM payment WHERE status = 'APPROVED' AND reconcile_result = 'MATCHED'"))
			.isEqualTo(60);
		assertThat(count("SELECT COUNT(*) FROM payment WHERE status = 'CLOSED' AND reconcile_result = 'MATCHED'"))
			.isEqualTo(10);
		assertThat(count("SELECT COUNT(*) FROM payment WHERE status = 'CANCELED' AND reconcile_result = 'REFUNDED'"))
			.isEqualTo(30);
		assertThat(seatValues()).hasSize(60).allMatch(value -> value.startsWith("RESERVED:"));
	}

	// 좌석을 잡고 결제를 준비한 뒤, 정해 둔 일을 겪게 한다. 결제 10건마다 정상 6건과 나머지 네 가지가 1건씩이다.
	private void pay(int i) {
		long memberId = i % 2 + 1;
		long scheduleId = i / SEATS_PER_SCHEDULE + 1;
		long seatId = i % SEATS_PER_SCHEDULE + 1;
		// 예매가 끝나면 입장 명단에서 빠지므로, 좌석을 잡기 전에 매번 입장시킨다.
		AdmissionTestHelper.admit(redis, scheduleId, memberId);
		seatHoldService.hold(memberId, scheduleId, new HoldRequest("req-" + i, List.of(seatId)));
		PreparePaymentResponse prepared = paymentService.prepare(memberId, new PreparePaymentRequest("req-" + i));
		String orderId = prepared.orderId();
		Scenario scenario = switch (i % 10) {
			case 6 -> Scenario.LEFT;
			case 7 -> Scenario.NO_ANSWER;
			case 8 -> Scenario.SERVER_STOPPED;
			case 9 -> Scenario.SAVE_AND_REFUND_FAILED;
			default -> Scenario.PAID;
		};
		scenarios.put(orderId, scenario);
		ConfirmPaymentRequest request = new ConfirmPaymentRequest(MockToss.paymentKey(orderId), orderId, prepared.amount());
		switch (scenario) {
			case LEFT -> {
			}
			case PAID -> paymentConfirmService.confirm(memberId, request);
			case NO_ANSWER -> {
				TOSS.noAnswer.add(orderId);
				assertPending(memberId, request);
			}
			case SERVER_STOPPED ->
				assertThatThrownBy(() -> paymentConfirmService.confirm(memberId, request)).isInstanceOf(ServerStopped.class);
			case SAVE_AND_REFUND_FAILED -> {
				// 결제 승인의 환불은 모두 실패한다. 앞 50건에 있는 5건은 첫 배치의 환불도 실패한다.
				TOSS.refundFailures.put(orderId, i < 50 ? 2 : 1);
				assertPending(memberId, request);
			}
		}
	}

	private void assertPending(long memberId, ConfirmPaymentRequest request) {
		assertThatThrownBy(() -> paymentConfirmService.confirm(memberId, request)).isInstanceOfSatisfying(
				BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_PENDING));
	}

	// 좌석을 잡은 지 15분이 지난 상태로 만든다. 시간 제한이 10분인 HELD 좌석은 Redis에서 사라지고, RESERVED는 남는다.
	private void passFifteenMinutes() {
		jdbc.update("UPDATE hold_group SET expires_at = ?", LocalDateTime.now().minusMinutes(6));
		for (String key : seatKeys()) {
			if (redis.opsForValue().get(key).startsWith("HELD:")) {
				redis.delete(key);
			}
		}
	}

	// 돈과 예매가 어긋난 결제. 돈이 나가 있는데 예매가 없거나, 예매가 있는데 돈이 나가 있지 않다.
	private List<String> mismatched() {
		Set<String> reserved = new HashSet<>(jdbc.queryForList("SELECT p.order_id FROM reservation r"
				+ " JOIN payment p ON p.id = r.payment_id WHERE r.status = 'CONFIRMED'", String.class));
		return scenarios.keySet().stream().filter(id -> TOSS.isPaid(id) != reserved.contains(id)).toList();
	}

	private Map<Scenario, Long> countByScenario(Iterable<String> orderIds) {
		Set<String> ids = new HashSet<>();
		orderIds.forEach(ids::add);
		return ids.stream().map(scenarios::get).collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
	}

	private List<String> seatValues() {
		return redis.opsForValue().multiGet(seatKeys());
	}

	// Redis를 다른 테스트와 함께 쓰므로 이 테스트가 쓰는 회차만 본다.
	private Set<String> seatKeys() {
		Set<String> keys = new HashSet<>(redis.keys("schedule_seat:{1}:*"));
		keys.addAll(redis.keys("schedule_seat:{2}:*"));
		return keys;
	}

	private long count(String sql) {
		return jdbc.queryForObject(sql, Long.class);
	}

	enum Scenario {

		// 정상 결제
		PAID,

		// 결제창에서 결제하지 않고 나감
		LEFT,

		// 토스는 승인했는데 승인의 답도 조회의 답도 오지 않음
		NO_ANSWER,

		// 토스 승인과 confirm.lua가 끝난 직후에 서버가 멈춤
		SERVER_STOPPED,

		// 예매 저장이 실패했고, 바로 이어진 환불도 실패함
		SAVE_AND_REFUND_FAILED

	}

	// 서버가 멈춘 것처럼 뒤의 코드를 모두 건너뛰게 한다. 우리 코드는 RuntimeException만 잡으므로 Error는 끝까지 올라간다.
	static class ServerStopped extends Error {
	}

	// 승인한 결제를 주문 번호로 기억하는 모의 결제
	static class MockToss extends TossPaymentClient {

		final Map<String, TossPayment> payments = new HashMap<>();

		// 승인과 조회의 답을 주지 않을 주문
		final Set<String> noAnswer = new HashSet<>();

		// 주문마다 앞으로 실패시킬 환불 횟수
		final Map<String, Integer> refundFailures = new HashMap<>();

		// 환불에 성공한 주문. 두 번 환불하면 두 번 들어간다.
		final List<String> refunds = new ArrayList<>();

		MockToss() {
			super(null, null);
		}

		static String paymentKey(String orderId) {
			return "pk-" + orderId;
		}

		boolean isPaid(String orderId) {
			return payments.containsKey(orderId) && payments.get(orderId).status().equals("DONE");
		}

		void clear() {
			payments.clear();
			noAnswer.clear();
			refundFailures.clear();
			refunds.clear();
		}

		@Override
		public TossPayment confirm(String paymentKey, String orderId, int amount) {
			save(orderId, "DONE", amount);
			return find(paymentKey);
		}

		@Override
		public TossPayment find(String paymentKey) {
			String orderId = orderId(paymentKey);
			if (noAnswer.contains(orderId)) {
				throw timeout();
			}
			return payments.get(orderId);
		}

		@Override
		public Optional<TossPayment> findByOrderId(String orderId) {
			return Optional.ofNullable(payments.get(orderId));
		}

		@Override
		public void cancel(String paymentKey, String cancelReason) {
			String orderId = orderId(paymentKey);
			int failures = refundFailures.getOrDefault(orderId, 0);
			if (failures > 0) {
				refundFailures.put(orderId, failures - 1);
				throw timeout();
			}
			refunds.add(orderId);
			save(orderId, "CANCELED", payments.get(orderId).totalAmount());
		}

		private void save(String orderId, String status, int amount) {
			payments.put(orderId, new TossPayment(paymentKey(orderId), orderId, status, amount,
					status.equals("DONE") ? amount : 0,
					OffsetDateTime.parse("2026-12-20T10:15:30+09:00")));
		}

		private static String orderId(String paymentKey) {
			return paymentKey.substring("pk-".length());
		}

		private static TossPaymentException timeout() {
			return new TossPaymentException(TossErrorType.UNKNOWN_RESULT, null, "read timed out", null);
		}

	}

}
