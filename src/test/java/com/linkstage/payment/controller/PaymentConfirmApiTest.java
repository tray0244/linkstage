package com.linkstage.payment.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.jayway.jsonpath.JsonPath;
import com.linkstage.TestcontainersConfiguration;
import com.linkstage.payment.client.TossErrorType;
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.client.TossPaymentException;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.show.SalesCloseTestHelper;

// 결제 승인 API. 토스는 모의 결제(@MockitoBean)로 바꾼다. 진짜 토스는 부르지 않는다.
// 시드의 1번 회차(좌석 1~20은 R석 110,000원, 21~50은 S석 88,000원)와 회원 1·2번으로 확인한다.
// 회원 1이 좌석 1·21을 잡고 결제를 준비한다. 회원 2의 선점(좌석 3)과 READY 결제는 건드리면 안 되는 다른 데이터다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class PaymentConfirmApiTest {

	static final long SCHEDULE_ID = 1L;

	static final String ACTIVE_KEY = "queue_active:{" + SCHEDULE_ID + "}";

	static final int AMOUNT = 110000 + 88000;

	static final OffsetDateTime TOSS_APPROVED_AT = OffsetDateTime.parse("2026-12-20T10:15:30+09:00");

	@Autowired
	WebApplicationContext context;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoBean
	TossPaymentClient toss;

	MockMvc mvc;

	String orderId;

	@BeforeEach
	void setUp() throws Exception {
		mvc = MockMvcBuilders.webAppContextSetup(context).build();
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1, 2);
		hold(1, "req-1", "[21, 1]");
		hold(2, "req-2", "[3]");
		orderId = prepare(1, "req-1");
		prepare(2, "req-2");
		given(toss.confirm(anyString(), anyString(), anyInt()))
			.willAnswer(inv -> new TossPayment(inv.getArgument(0), inv.getArgument(1), "DONE", inv.getArgument(2), inv.getArgument(2),
					TOSS_APPROVED_AT));

		assertThat(paymentStatus("req-1")).isEqualTo("READY");
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
		assertThat(reservationCount()).isZero();
		assertThat(seatStatuses(1, 21, 3)).containsOnly("AVAILABLE");
	}

	// reservation이 payment·hold_group을, payment·seat_hold가 hold_group을 가리키므로 이 순서로 지운다.
	@AfterEach
	void cleanUp() {
		redis.delete(redis.keys("schedule_seat:{" + SCHEDULE_ID + "}:*"));
		redis.delete(redis.keys("hold_request:{" + SCHEDULE_ID + "}:*"));
		redis.delete("queue_active:{" + SCHEDULE_ID + "}");
		jdbc.update("DELETE r FROM reservation r JOIN hold_group g ON g.id = r.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE p FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE sh FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id WHERE g.schedule_id = ?",
				SCHEDULE_ID);
		jdbc.update("DELETE FROM hold_group WHERE schedule_id = ?", SCHEDULE_ID);
		jdbc.update("UPDATE schedule_seat SET status = 'AVAILABLE' WHERE schedule_id = ?", SCHEDULE_ID);
		SalesCloseTestHelper.reopen(jdbc, SCHEDULE_ID);
	}

	@Test
	void 승인하면_200이고_결제_선점_회차_좌석_예매_Redis가_모두_확정된다() throws Exception {
		Map<String, Object> seat1 = seatRow(1);

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk())
			.andExpect(jsonPath("$.orderId").value(orderId))
			.andExpect(jsonPath("$.amount").value(AMOUNT))
			.andExpect(jsonPath("$.seats.length()").value(2))
			.andExpect(jsonPath("$.seats[0].seatId").value(1))
			.andExpect(jsonPath("$.seats[0].section").value(seat1.get("section")))
			.andExpect(jsonPath("$.seats[0].rowLabel").value(seat1.get("row_label")))
			.andExpect(jsonPath("$.seats[0].seatNo").value(seat1.get("seat_no")))
			.andExpect(jsonPath("$.seats[0].grade").value("R"))
			.andExpect(jsonPath("$.seats[1].seatId").value(21))
			.andExpect(jsonPath("$.seats[1].grade").value("S"));

		verify(toss, times(1)).confirm("pk-1", orderId, AMOUNT);
		verify(toss, never()).cancel(anyString(), anyString());
		Map<String, Object> payment = jdbc.queryForMap(
				"SELECT p.status, p.payment_key FROM payment p WHERE p.order_id = ?", orderId);
		assertThat(payment.get("status")).isEqualTo("APPROVED");
		assertThat(payment.get("payment_key")).isEqualTo("pk-1");
		assertThat(jdbc.queryForObject("SELECT approved_at FROM payment WHERE order_id = ?", LocalDateTime.class, orderId))
			.isEqualTo(TOSS_APPROVED_AT.atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime());
		assertThat(holdStatus("req-1")).isEqualTo("CONFIRMED");
		assertThat(jdbc.queryForList("SELECT sh.status FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id"
				+ " WHERE g.request_id = 'req-1'", String.class)).containsExactly("CONFIRMED", "CONFIRMED");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reservation r JOIN payment p ON p.id = r.payment_id"
				+ " WHERE p.order_id = ? AND r.status = 'CONFIRMED' AND r.member_id = 1", Long.class, orderId))
			.isEqualTo(2);
		assertThat(seatStatuses(1, 21)).containsOnly("RESERVED");
		assertThat(redis.opsForValue().get(seatKey(1))).isEqualTo("RESERVED:req-1");
		assertThat(redis.opsForValue().get(seatKey(21))).isEqualTo("RESERVED:req-1");
		assertThat(redis.getExpire(seatKey(1))).isEqualTo(-1L);
		// 다른 회원의 선점과 결제, 좌석은 그대로다.
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
		assertThat(holdStatus("req-2")).isEqualTo("HOLDING");
		assertThat(seatStatuses(3)).containsOnly("AVAILABLE");
		assertThat(redis.opsForValue().get(seatKey(3))).isEqualTo("HELD:req-2");
	}

	@Test
	void 확정한_뒤_Redis_좌석_키가_사라져도_좌석_현황은_RESERVED다() throws Exception {
		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk());
		// Redis가 다시 시작돼 키가 모두 사라진 상태를 만든다.
		redis.delete(redis.keys("schedule_seat:{" + SCHEDULE_ID + "}:*"));

		mvc.perform(get("/api/schedules/{id}/seats", SCHEDULE_ID))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.seats[?(@.seatId == 1)].status").value("RESERVED"))
			.andExpect(jsonPath("$.seats[?(@.seatId == 21)].status").value("RESERVED"))
			.andExpect(jsonPath("$.seats[?(@.seatId == 3)].status").value("AVAILABLE"));
	}

	@Test
	void 이미_승인된_결제로_다시_부르면_토스를_다시_부르지_않고_같은_200이다() throws Exception {
		String first = confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();

		String second = confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();

		assertThat(second).isEqualTo(first);
		verify(toss, times(1)).confirm(anyString(), anyString(), anyInt());
		assertThat(reservationCount()).isEqualTo(2);
	}

	@Test
	void 예매가_처음_확정되면_입장_명단에서_빠지고_다른_회원은_남는다() throws Exception {
		assertThat(isAdmitted(1)).isTrue();

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk());

		assertThat(isAdmitted(1)).isFalse();
		assertThat(isAdmitted(2)).isTrue();
	}

	@Test
	void 이미_승인된_결제를_다시_승인해도_다시_입장한_회원은_명단에_남는다() throws Exception {
		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk());
		assertThat(isAdmitted(1)).isFalse();
		// 표를 더 사려고 다시 줄을 서서 입장했다.
		AdmissionTestHelper.admit(redis, SCHEDULE_ID, 1);

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk());

		assertThat(isAdmitted(1)).isTrue();
	}

	@Test
	void 예매를_확정하지_못해_환불된_회원은_입장_명단에_남는다() throws Exception {
		insertReservationOfOther(1);

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict());

		assertCanceled("CONFIRM_FAILED");
		assertThat(isAdmitted(1)).isTrue();
	}

	// 입장 명단 키에 ZSET이 아닌 값을 넣어 Redis가 오류를 내게 한다.
	@Test
	void 입장_명단에서_빼지_못해도_예매는_확정되고_200이다() throws Exception {
		redis.delete(ACTIVE_KEY);
		redis.opsForValue().set(ACTIVE_KEY, "not-a-zset");
		assertThatThrownBy(() -> redis.opsForZSet().remove(ACTIVE_KEY, "1")).isInstanceOf(RuntimeException.class);

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk()).andExpect(jsonPath("$.orderId").value(orderId));

		assertThat(paymentStatus("req-1")).isEqualTo("APPROVED");
		assertThat(reservationCount("req-1")).isEqualTo(2);
		verify(toss, never()).cancel(anyString(), anyString());
	}

	@Test
	void 좌석을_잡고_예매_페이지에서_나가도_결제할_수_있다() throws Exception {
		mvc.perform(delete("/api/schedules/{id}/admission/me", SCHEDULE_ID).header("X-Member-Id", 1))
			.andExpect(status().isNoContent());
		assertThat(isAdmitted(1)).isFalse();
		assertThat(redis.opsForValue().get(seatKey(1))).isEqualTo("HELD:req-1");

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk());

		assertThat(reservationCount("req-1")).isEqualTo(2);
	}

	@Test
	void 종료_전에_잡은_좌석은_예매가_끝난_뒤에도_결제_준비와_승인을_하고_예매된다() throws Exception {
		hold(1, "req-9", "[5]");
		SalesCloseTestHelper.close(jdbc, SCHEDULE_ID);
		// 예매가 정말 끝났는지 먼저 본다.
		mvc.perform(post("/api/schedules/{id}/queue", SCHEDULE_ID).header("X-Member-Id", 2))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("SALES_CLOSED"));

		String lateOrderId = prepare(1, "req-9");
		confirm(1, "pk-9", lateOrderId, 110000).andExpect(status().isOk());

		assertThat(reservationCount("req-9")).isEqualTo(1);
		assertThat(seatStatuses(5)).containsOnly("RESERVED");
	}

	@Test
	void 값이_비었으면_400이고_토스를_부르지_않는다() throws Exception {
		confirm(1, "", orderId, AMOUNT).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
		mvc.perform(post("/api/payments/confirm").header("X-Member-Id", 1)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"paymentKey\": \"pk-1\", \"orderId\": \"" + orderId + "\"}"))
			.andExpect(status().isBadRequest());

		verify(toss, never()).confirm(anyString(), anyString(), anyInt());
		assertThat(paymentStatus("req-1")).isEqualTo("READY");
	}

	@Test
	void 금액이_다르면_400이고_토스를_부르지_않는다() throws Exception {
		confirm(1, "pk-1", orderId, AMOUNT - 1).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
			.andExpect(jsonPath("$.message").value("결제 금액이 맞지 않습니다."));

		verify(toss, never()).confirm(anyString(), anyString(), anyInt());
		assertThat(paymentStatus("req-1")).isEqualTo("READY");
	}

	@Test
	void 없는_orderId나_남의_orderId면_404이고_토스를_부르지_않는다() throws Exception {
		confirm(1, "pk-1", "no-such-order", AMOUNT).andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("NOT_FOUND"));
		confirm(2, "pk-1", orderId, AMOUNT).andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("NOT_FOUND"));

		verify(toss, never()).confirm(anyString(), anyString(), anyInt());
		assertThat(paymentStatus("req-1")).isEqualTo("READY");
	}

	@Test
	void 좌석을_풀어_닫힌_결제면_409이고_좌석이_풀렸다고_알린다() throws Exception {
		mvc.perform(delete("/api/holds/{requestId}", "req-1").header("X-Member-Id", 1))
			.andExpect(status().isNoContent());
		assertThat(paymentStatus("req-1")).isEqualTo("CLOSED");

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("HOLD_EXPIRED"))
			.andExpect(jsonPath("$.message").value("좌석이 풀렸습니다."));

		verify(toss, never()).confirm(anyString(), anyString(), anyInt());
	}

	@Test
	void Redis에서_선점이_끝났으면_409이고_EXPIRED로_적고_결제를_닫는다() throws Exception {
		redis.delete(seatKey(1));

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("HOLD_EXPIRED"))
			.andExpect(jsonPath("$.message").value("좌석이 만료되었습니다."));

		verify(toss, never()).confirm(anyString(), anyString(), anyInt());
		assertThat(holdStatus("req-1")).isEqualTo("EXPIRED");
		assertThat(paymentStatus("req-1")).isEqualTo("CLOSED");
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
	}

	@Test
	void 토스가_처리_중이면_202이고_결제는_READY다() throws Exception {
		givenTossFails(TossErrorType.PROCESSING, "IDEMPOTENT_REQUEST_PROCESSING", "이전 멱등 요청이 처리 중입니다.");

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.code").value("PAYMENT_PENDING"))
			.andExpect(jsonPath("$.message")
				.value("결제 결과를 확인하고 있습니다. 잠시 뒤 예매 목록에서 확인해 주세요. 예매가 없으면 결제 금액은 자동으로 환불됩니다."));

		verify(toss).confirm("pk-1", orderId, AMOUNT);
		assertThat(paymentStatus("req-1")).isEqualTo("READY");
		assertThat(reservationCount()).isZero();
	}

	@Test
	void 토스가_사용자_쪽_문제로_거절하면_402와_토스_문구이고_다른_카드로_다시_결제할_수_있다() throws Exception {
		givenTossFails(TossErrorType.REJECTED, "REJECT_CARD_PAYMENT", "한도초과 혹은 잔액부족으로 결제에 실패했습니다.");

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isPaymentRequired())
			.andExpect(jsonPath("$.code").value("PAYMENT_REJECTED"))
			.andExpect(jsonPath("$.message").value("한도초과 혹은 잔액부족으로 결제에 실패했습니다."));

		assertThat(paymentStatus("req-1")).isEqualTo("READY");
		assertThat(holdStatus("req-1")).isEqualTo("HOLDING");
		assertThat(redis.opsForValue().get(seatKey(1))).isEqualTo("HELD:req-1");
		assertThat(reservationCount()).isZero();

		// 다른 카드로 결제창을 다시 열면 paymentKey가 새로 나온다. 같은 orderId로 승인된다.
		given(toss.confirm(eq("pk-2"), anyString(), anyInt()))
			.willReturn(new TossPayment("pk-2", orderId, "DONE", AMOUNT, AMOUNT, TOSS_APPROVED_AT));
		confirm(1, "pk-2", orderId, AMOUNT).andExpect(status().isOk());
		assertThat(paymentStatus("req-1")).isEqualTo("APPROVED");
	}

	@Test
	void 우리_서버_문제로_거절하면_500이고_결제는_READY다() throws Exception {
		givenTossFails(TossErrorType.SERVER_ERROR, "UNAUTHORIZED_KEY", "인증되지 않은 시크릿 키 혹은 클라이언트 키 입니다.");

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isInternalServerError())
			.andExpect(jsonPath("$.code").value("PAYMENT_FAILED"))
			.andExpect(jsonPath("$.message").value("결제를 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."));

		assertThat(paymentStatus("req-1")).isEqualTo("READY");
		assertThat(reservationCount()).isZero();
	}

	@Test
	void 토스_응답을_못_받았는데_조회해_보니_승인됐으면_이어서_확정하고_200이다() throws Exception {
		givenTossFails(TossErrorType.UNKNOWN_RESULT, null, "read timed out");
		given(toss.find("pk-1")).willReturn(tossPayment("pk-1", orderId, "DONE", AMOUNT));

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isOk())
			.andExpect(jsonPath("$.orderId").value(orderId));

		verify(toss, times(1)).find("pk-1");
		assertThat(paymentStatus("req-1")).isEqualTo("APPROVED");
		assertThat(reservationCount()).isEqualTo(2);
	}

	@ParameterizedTest
	@ValueSource(strings = { "ABORTED", "EXPIRED", "CANCELED" })
	void 조회해_보니_승인되지_않고_끝났으면_402이고_결제는_READY다(String tossStatus) throws Exception {
		givenTossFails(TossErrorType.UNKNOWN_RESULT, null, "read timed out");
		given(toss.find("pk-1")).willReturn(tossPayment("pk-1", orderId, tossStatus, AMOUNT));

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isPaymentRequired())
			.andExpect(jsonPath("$.code").value("PAYMENT_REJECTED"));

		assertNothingConfirmed();
	}

	@Test
	void 조회해_보니_아직_IN_PROGRESS면_202이고_결제는_READY다() throws Exception {
		givenTossFails(TossErrorType.UNKNOWN_RESULT, null, "read timed out");
		given(toss.find("pk-1")).willReturn(tossPayment("pk-1", orderId, "IN_PROGRESS", AMOUNT));

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.code").value("PAYMENT_PENDING"));

		assertNothingConfirmed();
	}

	@Test
	void 조회도_실패하면_202이고_결제는_READY다() throws Exception {
		givenTossFails(TossErrorType.UNKNOWN_RESULT, null, "read timed out");
		given(toss.find("pk-1"))
			.willThrow(new TossPaymentException(TossErrorType.UNKNOWN_RESULT, null, "read timed out", null));

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.code").value("PAYMENT_PENDING"));

		verify(toss, times(1)).find("pk-1");
		assertNothingConfirmed();
	}

	// 가상계좌는 입금 전에도 토스 승인이 성공한다. 이때 토스 상태는 WAITING_FOR_DEPOSIT이다.
	@Test
	void 승인이_성공해도_입금_전인_가상계좌면_202이고_예매를_만들지_않는다() throws Exception {
		given(toss.confirm("pk-1", orderId, AMOUNT))
			.willReturn(new TossPayment("pk-1", orderId, "WAITING_FOR_DEPOSIT", AMOUNT, AMOUNT, null));

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.code").value("PAYMENT_PENDING"));

		verify(toss, never()).find(anyString());
		assertNothingConfirmed();
	}

	// 회원 2가 pk-2로 결제를 끝냈다. 회원 1이 자기 주문에 pk-2를 보내면, 토스는 멱등키가 같아 회원 2 주문의 승인 응답을 준다.
	@Test
	void 다른_주문의_paymentKey를_보내면_400이고_두_결제가_모두_그대로다() throws Exception {
		String otherOrderId = prepare(2, "req-2");
		confirm(2, "pk-2", otherOrderId, 110000).andExpect(status().isOk());
		assertThat(reservationCount()).isEqualTo(1);
		given(toss.confirm("pk-2", orderId, AMOUNT)).willReturn(tossPayment("pk-2", otherOrderId, "DONE", 110000));

		confirm(1, "pk-2", orderId, AMOUNT).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
			.andExpect(jsonPath("$.message").value("결제 정보가 주문과 맞지 않습니다."));

		// pk-2는 회원 2의 결제다. 취소하면 회원 2가 환불된다.
		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(paymentStatus("req-2")).isEqualTo("APPROVED");
		assertThat(holdStatus("req-2")).isEqualTo("CONFIRMED");
		assertThat(redis.opsForValue().get(seatKey(3))).isEqualTo("RESERVED:req-2");
		assertThat(reservationCount()).isEqualTo(1);
		assertThat(paymentStatus("req-1")).isEqualTo("READY");
		assertThat(redis.opsForValue().get(seatKey(1))).isEqualTo("HELD:req-1");
	}

	@Test
	void 토스가_준_금액만_달라도_400이고_아무것도_바꾸지_않는다() throws Exception {
		given(toss.confirm("pk-1", orderId, AMOUNT)).willReturn(tossPayment("pk-1", orderId, "DONE", AMOUNT - 1));

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.message").value("결제 정보가 주문과 맞지 않습니다."));

		assertNothingConfirmed();
	}

	@Test
	void 조회_응답의_orderId가_달라도_400이고_아무것도_바꾸지_않는다() throws Exception {
		givenTossFails(TossErrorType.UNKNOWN_RESULT, "ALREADY_PROCESSED_PAYMENT", "이미 처리된 결제 입니다.");
		given(toss.find("pk-1")).willReturn(tossPayment("pk-1", "other-order", "DONE", AMOUNT));

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.message").value("결제 정보가 주문과 맞지 않습니다."));

		assertNothingConfirmed();
	}

	@Test
	void 토스_승인_사이에_Redis_선점이_끝나면_토스를_취소하고_409다() throws Exception {
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> {
			// 토스를 기다리는 동안 선점 시간이 끝나 좌석 키가 사라진 상태를 만든다.
			redis.delete(seatKey(1));
			return tossPayment("pk-1", orderId, "DONE", AMOUNT);
		});

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("HOLD_EXPIRED"))
			.andExpect(jsonPath("$.message").value("좌석이 만료되어 결제를 취소했습니다."));

		verify(toss, times(1)).cancel("pk-1", "좌석 만료로 자동 취소");
		assertCanceled("HOLD_EXPIRED");
		assertThat(holdStatus("req-1")).isEqualTo("HOLDING");
		// confirm.lua는 하나라도 내 선점이 아니면 아무것도 바꾸지 않는다.
		assertThat(redis.opsForValue().get(seatKey(21))).isEqualTo("HELD:req-1");
	}

	// 돈은 나갔는데 결제가 이미 닫힌 경우다. 닫힌 결제도 취소로 바꿔야 한다.
	@Test
	void 토스_승인_사이에_좌석을_풀어_결제가_닫혔어도_토스를_취소하고_CANCELED로_바꾼다() throws Exception {
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> {
			mvc.perform(delete("/api/holds/{requestId}", "req-1").header("X-Member-Id", 1))
				.andExpect(status().isNoContent());
			assertThat(paymentStatus("req-1")).isEqualTo("CLOSED");
			return tossPayment("pk-1", orderId, "DONE", AMOUNT);
		});

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict())
			.andExpect(jsonPath("$.message").value("좌석이 만료되어 결제를 취소했습니다."));

		verify(toss, times(1)).cancel("pk-1", "좌석 만료로 자동 취소");
		assertCanceled("HOLD_EXPIRED");
		assertThat(holdStatus("req-1")).isEqualTo("RELEASED");
	}

	// 좌석 1에 회원 2의 예매가 이미 있어서 active_seat_uk가 DB 확정을 막는다. Redis가 다시 시작돼 팔린 좌석을 또 잡으면 이렇게 된다.
	@Test
	void DB_확정이_실패하면_모두_되돌리고_토스를_취소하고_RESERVED를_지우고_409다() throws Exception {
		insertReservationOfOther(1);
		AtomicReference<String> paymentAtCancel = new AtomicReference<>();
		AtomicReference<String> seatAtCancel = new AtomicReference<>();
		willAnswer(inv -> {
			paymentAtCancel.set(paymentStatus("req-1"));
			seatAtCancel.set(redis.opsForValue().get(seatKey(1)));
			return null;
		}).given(toss).cancel(anyString(), anyString());

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("HOLD_EXPIRED"))
			.andExpect(jsonPath("$.message").value("예매를 확정하지 못해 결제를 취소했습니다."));

		verify(toss, times(1)).cancel("pk-1", "예매 확정 실패로 자동 취소");
		// 토스를 취소할 때 CANCELED는 이미 적혀 있고, confirm.lua가 바꾼 좌석은 아직 그대로다.
		assertThat(paymentAtCancel.get()).isEqualTo("CANCELED");
		assertThat(seatAtCancel.get()).isEqualTo("RESERVED:req-1");
		assertCanceled("CONFIRM_FAILED");
		assertReservedDeleted();
		// DB 확정에서 바꾼 것은 모두 되돌려진다.
		assertThat(holdStatus("req-1")).isEqualTo("HOLDING");
		assertThat(jdbc.queryForList("SELECT sh.status FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id"
				+ " WHERE g.request_id = 'req-1'", String.class)).containsExactly("HELD", "HELD");
		assertThat(seatStatuses(1, 21)).containsOnly("AVAILABLE");
	}

	// 좌석 키에 문자열이 아닌 값을 넣어 Lua의 GET이 오류를 내게 한다. confirm.lua도 unconfirm.lua도 실패한다.
	@Test
	void confirm_lua에서_Redis_오류가_나면_토스를_취소하고_RESERVED를_지우지_못해도_409다() throws Exception {
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> {
			redis.delete(seatKey(1));
			redis.opsForList().rightPush(seatKey(1), "not-a-string");
			return tossPayment("pk-1", orderId, "DONE", AMOUNT);
		});

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict())
			.andExpect(jsonPath("$.message").value("예매를 확정하지 못해 결제를 취소했습니다."));

		verify(toss, times(1)).cancel("pk-1", "예매 확정 실패로 자동 취소");
		assertCanceled("CONFIRM_FAILED");
	}

	@Test
	void 토스_취소가_실패하면_202이고_CANCELED로_남기고_RESERVED는_지운다() throws Exception {
		insertReservationOfOther(1);
		willThrow(new TossPaymentException(TossErrorType.UNKNOWN_RESULT, null, "read timed out", null)).given(toss)
			.cancel(anyString(), anyString());

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.code").value("PAYMENT_PENDING"));

		verify(toss, times(1)).cancel("pk-1", "예매 확정 실패로 자동 취소");
		assertCanceled("CONFIRM_FAILED");
		assertReservedDeleted();
	}

	// 회원 2의 결제에 pk-1을 넣어 둔다. 그러면 payment_key UNIQUE 때문에 DB 확정도, CANCELED 적기도 실패한다.
	@Test
	void CANCELED를_적지_못하면_202이고_토스를_취소하지_않고_RESERVED를_남긴다() throws Exception {
		assertThat(jdbc.update("UPDATE payment p JOIN hold_group g ON g.id = p.hold_group_id"
				+ " SET p.payment_key = 'pk-1' WHERE g.request_id = 'req-2'")).isEqualTo(1);

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.code").value("PAYMENT_PENDING"));

		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(paymentStatus("req-1")).isEqualTo("READY");
		assertThat(redis.opsForValue().get(seatKey(1))).isEqualTo("RESERVED:req-1");
		assertThat(redis.opsForValue().get(seatKey(21))).isEqualTo("RESERVED:req-1");
		assertThat(reservationCount("req-1")).isZero();
	}

	@Test
	void 취소한_결제로_다시_승인하면_토스를_부르지_않고_409다() throws Exception {
		insertReservationOfOther(1);
		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict());
		assertCanceled("CONFIRM_FAILED");
		// RESERVED를 지우지 못한 상태를 만든다. 좌석 키가 남아 있으면 선점 검사는 통과한다.
		redis.opsForValue().set(seatKey(1), "RESERVED:req-1");
		redis.opsForValue().set(seatKey(21), "RESERVED:req-1");

		confirm(1, "pk-1", orderId, AMOUNT).andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("HOLD_EXPIRED"))
			.andExpect(jsonPath("$.message").value("예매를 확정하지 못한 결제입니다. 좌석을 다시 골라 주세요."));

		verify(toss, times(1)).confirm(anyString(), anyString(), anyInt());
		verify(toss, times(1)).cancel(anyString(), anyString());
	}

	@Test
	void 회원_번호_헤더가_없으면_401이다() throws Exception {
		mvc.perform(post("/api/payments/confirm").contentType(MediaType.APPLICATION_JSON)
			.content("{\"paymentKey\": \"pk-1\", \"orderId\": \"" + orderId + "\", \"amount\": " + AMOUNT + "}"))
			.andExpect(status().isUnauthorized());
	}

	private void assertNothingConfirmed() {
		verify(toss, never()).cancel(anyString(), anyString());
		assertThat(paymentStatus("req-1")).isEqualTo("READY");
		assertThat(holdStatus("req-1")).isEqualTo("HOLDING");
		assertThat(redis.opsForValue().get(seatKey(1))).isEqualTo("HELD:req-1");
		assertThat(reservationCount()).isZero();
	}

	// 회원 1의 결제가 취소됐고 예매가 없다. 회원 2의 선점과 결제는 그대로다.
	private void assertCanceled(String failReason) {
		Map<String, Object> payment = jdbc
			.queryForMap("SELECT status, payment_key, fail_reason FROM payment WHERE order_id = ?", orderId);
		assertThat(payment.get("status")).isEqualTo("CANCELED");
		assertThat(payment.get("payment_key")).isEqualTo("pk-1");
		assertThat(payment.get("fail_reason")).isEqualTo(failReason);
		assertThat(reservationCount("req-1")).isZero();
		assertThat(paymentStatus("req-2")).isEqualTo("READY");
		assertThat(redis.opsForValue().get(seatKey(3))).isEqualTo("HELD:req-2");
	}

	private void assertReservedDeleted() {
		assertThat(redis.hasKey(seatKey(1))).isFalse();
		assertThat(redis.hasKey(seatKey(21))).isFalse();
	}

	// 회원 2의 CONFIRMED 예매를 이 좌석에 넣는다.
	private void insertReservationOfOther(long seatId) {
		assertThat(jdbc.update("INSERT INTO reservation (member_id, schedule_seat_id, hold_group_id, payment_id, status,"
				+ " confirmed_at) SELECT g.member_id, ss.id, g.id, p.id, 'CONFIRMED', NOW(6) FROM hold_group g"
				+ " JOIN payment p ON p.hold_group_id = g.id JOIN schedule_seat ss ON ss.schedule_id = g.schedule_id"
				+ " WHERE g.request_id = 'req-2' AND ss.seat_id = ?", seatId)).isEqualTo(1);
	}

	private static TossPayment tossPayment(String paymentKey, String orderId, String status, int amount) {
		return new TossPayment(paymentKey, orderId, status, amount, amount, TOSS_APPROVED_AT);
	}

	private void givenTossFails(TossErrorType type, String code, String message) {
		given(toss.confirm(anyString(), anyString(), anyInt()))
			.willThrow(new TossPaymentException(type, code, message, null));
	}

	private void hold(long memberId, String requestId, String seatIds) throws Exception {
		mvc.perform(post("/api/schedules/{id}/holds", SCHEDULE_ID).header("X-Member-Id", memberId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"requestId\": \"" + requestId + "\", \"seatIds\": " + seatIds + "}"))
			.andExpect(status().isCreated());
	}

	private String prepare(long memberId, String requestId) throws Exception {
		String body = mvc.perform(post("/api/payments").header("X-Member-Id", memberId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"requestId\": \"" + requestId + "\"}"))
			.andExpect(status().isOk())
			.andReturn()
			.getResponse()
			.getContentAsString();
		return JsonPath.read(body, "$.orderId");
	}

	private ResultActions confirm(long memberId, String paymentKey, String orderId, int amount) throws Exception {
		return mvc.perform(post("/api/payments/confirm").header("X-Member-Id", memberId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"paymentKey\": \"" + paymentKey + "\", \"orderId\": \"" + orderId + "\", \"amount\": " + amount
					+ "}"));
	}

	private boolean isAdmitted(long memberId) {
		return redis.opsForZSet().score(ACTIVE_KEY, String.valueOf(memberId)) != null;
	}

	private String seatKey(long seatId) {
		return "schedule_seat:{" + SCHEDULE_ID + "}:" + seatId;
	}

	private Map<String, Object> seatRow(long seatId) {
		return jdbc.queryForMap("SELECT section, row_label, seat_no FROM seat WHERE id = ?", seatId);
	}

	private List<String> seatStatuses(long... seatIds) {
		StringBuilder in = new StringBuilder();
		for (long id : seatIds) {
			in.append(in.isEmpty() ? "" : ",").append(id);
		}
		return jdbc.queryForList("SELECT status FROM schedule_seat WHERE schedule_id = ? AND seat_id IN (" + in + ")",
				String.class, SCHEDULE_ID);
	}

	private String holdStatus(String requestId) {
		return jdbc.queryForObject("SELECT status FROM hold_group WHERE request_id = ?", String.class, requestId);
	}

	private String paymentStatus(String requestId) {
		return jdbc.queryForObject(
				"SELECT p.status FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.request_id = ?",
				String.class, requestId);
	}

	private long reservationCount(String requestId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM reservation r JOIN hold_group g ON g.id = r.hold_group_id"
				+ " WHERE g.request_id = ?", Long.class, requestId);
	}

	private long reservationCount() {
		return jdbc.queryForObject("SELECT COUNT(*) FROM reservation r JOIN hold_group g ON g.id = r.hold_group_id"
				+ " WHERE g.schedule_id = ?", Long.class, SCHEDULE_ID);
	}

}
