package com.linkstage.seat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.payment.service.PaymentCloser;
import com.linkstage.payment.service.PaymentService;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.seat.dto.HoldRequest;

// 선점을 RELEASED·EXPIRED로 적는 트랜잭션에서 그 선점의 READY 결제도 닫히는지 확인한다.
// 회원 2의 선점(req-2)과 READY 결제는 건드리면 안 되는 다른 데이터다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class SeatHoldPaymentCloseTest {

	static final long SCHEDULE_ID = 1L;

	@Autowired
	SeatHoldService seatHoldService;

	@Autowired
	PaymentService paymentService;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoSpyBean
	PaymentCloser paymentCloser;

	@BeforeEach
	void setUp() {
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1, 2);
		seatHoldService.hold(1L, SCHEDULE_ID, new HoldRequest("req-1", List.of(1L, 2L)));
		seatHoldService.hold(2L, SCHEDULE_ID, new HoldRequest("req-2", List.of(3L)));
		paymentService.prepare(2L, new PreparePaymentRequest("req-2"));
		assertThat(holdStatus("req-1")).isEqualTo("HOLDING");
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

	@Test
	void 결제_준비_뒤_좌석을_풀면_RELEASED가_되고_READY_결제가_CLOSED로_닫힌다() {
		paymentService.prepare(1L, new PreparePaymentRequest("req-1"));
		assertThat(paymentStatus("req-1")).isEqualTo("READY");

		seatHoldService.release(1L, "req-1");

		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
		assertThat(paymentStatus("req-1")).isEqualTo("CLOSED");
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	@Test
	void READY가_아닌_결제는_좌석을_풀어도_바뀌지_않는다() {
		paymentService.prepare(1L, new PreparePaymentRequest("req-1"));
		// 승인 상태가 아직 없어서, 승인 중인 결제를 DB 값으로 흉내 낸다.
		setPaymentStatus("req-1", "IN_PROGRESS");

		seatHoldService.release(1L, "req-1");

		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
		assertThat(paymentStatus("req-1")).isEqualTo("IN_PROGRESS");
	}

	@Test
	void Redis에서_만료된_선점을_풀면_EXPIRED로_적고_READY_결제를_닫는다() {
		paymentService.prepare(1L, new PreparePaymentRequest("req-1"));
		expireInRedis();

		seatHoldService.release(1L, "req-1");

		assertThat(holdStatus("req-1")).isEqualTo("EXPIRED");
		assertThat(paymentStatus("req-1")).isEqualTo("CLOSED");
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	@Test
	void 결제_준비가_만료를_만나면_EXPIRED로_적고_READY_결제를_닫는다() {
		paymentService.prepare(1L, new PreparePaymentRequest("req-1"));
		expireInRedis();

		assertThatThrownBy(() -> paymentService.prepare(1L, new PreparePaymentRequest("req-1")))
			.isInstanceOfSatisfying(BusinessException.class,
					e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.HOLD_EXPIRED));

		assertThat(holdStatus("req-1")).isEqualTo("EXPIRED");
		assertThat(paymentStatus("req-1")).isEqualTo("CLOSED");
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	@Test
	void 결제_닫기가_실패하면_선점_상태도_바뀌지_않는다() {
		paymentService.prepare(1L, new PreparePaymentRequest("req-1"));
		// paymentCloser는 트랜잭션 프록시다. 프록시에 설정하면 MANDATORY 검사가 먼저 돌아 실패하므로 안쪽 spy에 설정한다.
		PaymentCloser spy = AopTestUtils.getUltimateTargetObject(paymentCloser);
		doThrow(new DataAccessResourceFailureException("DB 연결 끊김")).when(spy).closeReady(anyLong());

		assertThatThrownBy(() -> seatHoldService.release(1L, "req-1"))
			.isInstanceOf(DataAccessResourceFailureException.class);

		assertThat(holdStatus("req-1")).isEqualTo("HOLDING");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id"
				+ " WHERE g.request_id = 'req-1' AND sh.status = 'HELD'", Long.class)).isEqualTo(2);
		assertThat(paymentStatus("req-1")).isEqualTo("READY");
	}

	@Test
	void 결제가_없는_선점을_풀면_지금처럼_RELEASED가_된다() {
		seatHoldService.release(1L, "req-1");

		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment p JOIN hold_group g ON g.id = p.hold_group_id"
				+ " WHERE g.request_id = 'req-1'", Long.class)).isZero();
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	// Redis 좌석 키가 TTL로 사라진 상황을 만든다.
	private void expireInRedis() {
		redis.delete(List.of("schedule_seat:{" + SCHEDULE_ID + "}:1", "schedule_seat:{" + SCHEDULE_ID + "}:2"));
	}

	private String holdStatus(String requestId) {
		return jdbc.queryForObject("SELECT status FROM hold_group WHERE request_id = ?", String.class, requestId);
	}

	private String paymentStatus(String requestId) {
		return jdbc.queryForObject(
				"SELECT p.status FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.request_id = ?",
				String.class, requestId);
	}

	private void setPaymentStatus(String requestId, String status) {
		jdbc.update("UPDATE payment p JOIN hold_group g ON g.id = p.hold_group_id SET p.status = ? WHERE g.request_id = ?",
				status, requestId);
	}

}
