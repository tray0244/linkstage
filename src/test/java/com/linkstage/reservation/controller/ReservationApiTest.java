package com.linkstage.reservation.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.queue.repository.AdmissionTestHelper;

import jakarta.persistence.EntityManagerFactory;

// 내 예매 목록 API. 예매는 실제 API(좌석 잡기 → 결제 준비 → 결제 승인)로 만든다. 토스만 모의 결제(@MockitoBean)다.
// 시드의 1번 회차(12-24 19시)와 2번 회차(12-25 19시), 회원 1·2번으로 확인한다. 좌석 1~20은 R석 110,000원, 21~50은 S석 88,000원이다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class ReservationApiTest {

	static final List<Long> SCHEDULE_IDS = List.of(1L, 2L);

	static final String APPROVED_AT = "2026-12-20T10:15:30+09:00";

	@Autowired
	WebApplicationContext context;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	EntityManagerFactory entityManagerFactory;

	@MockitoBean
	TossPaymentClient toss;

	MockMvc mvc;

	@BeforeEach
	void setUp() {
		mvc = MockMvcBuilders.webAppContextSetup(context).build();
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reservation", Long.class)).isZero();
	}

	// reservation이 payment·hold_group을, payment·seat_hold가 hold_group을 가리키므로 이 순서로 지운다.
	@AfterEach
	void cleanUp() {
		for (long scheduleId : SCHEDULE_IDS) {
			redis.delete(redis.keys("schedule_seat:{" + scheduleId + "}:*"));
			redis.delete(redis.keys("hold_request:{" + scheduleId + "}:*"));
			redis.delete("queue_active:{" + scheduleId + "}");
			jdbc.update("DELETE r FROM reservation r JOIN hold_group g ON g.id = r.hold_group_id WHERE g.schedule_id = ?",
					scheduleId);
			jdbc.update("DELETE p FROM payment p JOIN hold_group g ON g.id = p.hold_group_id WHERE g.schedule_id = ?",
					scheduleId);
			jdbc.update(
					"DELETE sh FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id WHERE g.schedule_id = ?",
					scheduleId);
			jdbc.update("DELETE FROM hold_group WHERE schedule_id = ?", scheduleId);
			jdbc.update("UPDATE schedule_seat SET status = 'AVAILABLE' WHERE schedule_id = ?", scheduleId);
		}
	}

	@Test
	void 한_번에_결제한_좌석_두_개는_한_건으로_나온다() throws Exception {
		String orderId = book(1, 1, "req-1", "[1, 21]", APPROVED_AT);
		assertThat(reservationCount(orderId)).isEqualTo(2);

		String body = list(1).andExpect(jsonPath("$.length()").value(1))
			.andExpect(jsonPath("$[0].orderId").value(orderId))
			.andExpect(jsonPath("$[0].showTitle").value("링크스테이지 콘서트"))
			.andExpect(jsonPath("$[0].venueName").value("링크홀"))
			.andExpect(jsonPath("$[0].startsAt").value("2027-12-24T19:00:00"))
			.andExpect(jsonPath("$[0].amount").value(110000 + 88000))
			.andExpect(jsonPath("$[0].confirmedAt").value(serverTime(APPROVED_AT)))
			.andExpect(jsonPath("$[0].seats[*].seatId").value(contains(1, 21)))
			.andReturn().getResponse().getContentAsString();

		// 좌석의 칸 이름과 값이 결제 승인 응답과 같다. 이미 승인된 결제라 처음과 같은 응답이 온다.
		String confirmed = confirm(1, orderId).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<Object>read(body, "$[0].seats")).isEqualTo(JsonPath.<Object>read(confirmed, "$.seats"));
	}

	@Test
	void 좌석은_저장된_순서와_관계없이_seatId가_작은_것부터_나온다() throws Exception {
		String orderId = book(1, 1, "req-1", "[1, 21]", APPROVED_AT);
		// 좌석 1의 예매 행을 좌석 21의 행보다 뒤로 보낸다.
		assertThat(jdbc.update("UPDATE reservation r JOIN schedule_seat ss ON ss.id = r.schedule_seat_id"
				+ " SET r.id = r.id + 100 WHERE ss.seat_id = 1")).isEqualTo(1);
		assertThat(jdbc.queryForList("SELECT ss.seat_id FROM reservation r JOIN schedule_seat ss"
				+ " ON ss.id = r.schedule_seat_id ORDER BY r.id", Long.class)).containsExactly(21L, 1L);

		list(1).andExpect(jsonPath("$[*].orderId").value(contains(orderId)))
			.andExpect(jsonPath("$[0].seats[*].seatId").value(contains(1, 21)));
	}

	@Test
	void 결제_두_건은_두_건으로_나온다() throws Exception {
		String first = book(1, 1, "req-1", "[1]", APPROVED_AT);
		String second = book(1, 1, "req-2", "[2, 3]", APPROVED_AT);

		list(1).andExpect(jsonPath("$[*].orderId").value(containsInAnyOrder(first, second)))
			.andExpect(jsonPath("$[?(@.orderId == '" + first + "')].seats[*].seatId").value(contains(1)))
			.andExpect(jsonPath("$[?(@.orderId == '" + first + "')].amount").value(110000))
			.andExpect(jsonPath("$[?(@.orderId == '" + second + "')].seats[*].seatId").value(contains(2, 3)))
			.andExpect(jsonPath("$[?(@.orderId == '" + second + "')].amount").value(220000));
	}

	@Test
	void 확정_시각이_늦은_것부터_나오고_같으면_나중에_만든_결제부터_나온다() throws Exception {
		String at1010 = book(1, 1, "req-1", "[1]", "2026-12-20T10:10:00+09:00");
		String at1030 = book(1, 1, "req-2", "[2]", "2026-12-20T10:30:00+09:00");
		String at1020 = book(1, 1, "req-3", "[3]", "2026-12-20T10:20:00+09:00");
		String at1020Later = book(1, 1, "req-4", "[4]", "2026-12-20T10:20:00+09:00");

		list(1).andExpect(jsonPath("$[*].orderId").value(contains(at1030, at1020Later, at1020, at1010)));
	}

	@Test
	void 회차가_다르면_각자의_공연_시작_시각이_나온다() throws Exception {
		String schedule1 = book(1, 1, "req-1", "[1]", APPROVED_AT);
		String schedule2 = book(1, 2, "req-2", "[1]", APPROVED_AT);

		list(1).andExpect(jsonPath("$.length()").value(2))
			.andExpect(jsonPath("$[?(@.orderId == '" + schedule1 + "')].startsAt").value("2027-12-24T19:00:00"))
			.andExpect(jsonPath("$[?(@.orderId == '" + schedule2 + "')].startsAt").value("2027-12-25T19:00:00"));
	}

	@Test
	void 다른_회원의_예매는_나오지_않는다() throws Exception {
		String mine = book(1, 1, "req-1", "[1]", APPROVED_AT);
		String others = book(2, 1, "req-2", "[2]", APPROVED_AT);

		list(1).andExpect(jsonPath("$[*].orderId").value(contains(mine)));
		list(2).andExpect(jsonPath("$[*].orderId").value(contains(others)));
	}

	@Test
	void 예매가_없으면_200이고_빈_목록이다() throws Exception {
		String others = book(2, 1, "req-2", "[2]", APPROVED_AT);
		assertThat(reservationCount(others)).isEqualTo(1);

		list(1).andExpect(jsonPath("$").isArray()).andExpect(jsonPath("$").isEmpty());
	}

	@Test
	void 승인하지_않은_결제와_환불된_결제는_나오지_않는다() throws Exception {
		String confirmed = book(1, 1, "req-1", "[1]", APPROVED_AT);
		String ready = holdAndPrepare(1, 1, "req-2", "[2]");
		String refunded = holdAndPrepare(1, 1, "req-3", "[3]");
		// 토스가 승인하는 동안 좌석 키가 사라져 예매를 확정하지 못한다. 그러면 결제를 환불한다.
		given(toss.confirm(anyString(), anyString(), anyInt())).willAnswer(inv -> {
			redis.delete("schedule_seat:{1}:3");
			return tossPayment(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), APPROVED_AT);
		});
		confirm(1, refunded).andExpect(status().isConflict());
		assertThat(paymentStatus(ready)).isEqualTo("READY");
		assertThat(paymentStatus(refunded)).isEqualTo("CANCELED");

		list(1).andExpect(jsonPath("$[*].orderId").value(contains(confirmed)));
	}

	// 예매 취소는 아직 없다. 취소된 예매 행을 DB에 직접 만든다.
	@Test
	void 취소된_예매는_나오지_않는다() throws Exception {
		String confirmed = book(1, 1, "req-1", "[1]", APPROVED_AT);
		String canceled = book(1, 1, "req-2", "[2]", APPROVED_AT);
		assertThat(jdbc.update("UPDATE reservation r JOIN payment p ON p.id = r.payment_id SET r.status = 'CANCELED'"
				+ " WHERE p.order_id = ?", canceled)).isEqualTo(1);

		list(1).andExpect(jsonPath("$[*].orderId").value(contains(confirmed)));
	}

	@Test
	void 예매가_늘어도_쿼리는_한_번이다() throws Exception {
		book(1, 1, "req-1", "[1]", APPROVED_AT);
		assertThat(queryCountOfList(1)).isEqualTo(1);

		book(1, 1, "req-2", "[2, 21]", APPROVED_AT);
		book(1, 2, "req-3", "[1]", APPROVED_AT);
		assertThat(queryCountOfList(3)).isEqualTo(1);
	}

	@Test
	void 회원_번호_헤더가_없으면_401이다() throws Exception {
		mvc.perform(get("/api/reservations/me"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
	}

	private ResultActions list(long memberId) throws Exception {
		return mvc.perform(get("/api/reservations/me").header("X-Member-Id", memberId)).andExpect(status().isOk());
	}

	// 회원 1의 목록을 한 번 부르는 동안 Hibernate가 DB에 보낸 쿼리 수
	private long queryCountOfList(int expectedSize) throws Exception {
		Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
		statistics.setStatisticsEnabled(true);
		try {
			statistics.clear();
			list(1).andExpect(jsonPath("$.length()").value(expectedSize));
			return statistics.getPrepareStatementCount();
		}
		finally {
			statistics.setStatisticsEnabled(false);
		}
	}

	// 좌석을 잡고 결제까지 끝낸다. 예매 번호(orderId)를 돌려준다.
	private String book(long memberId, long scheduleId, String requestId, String seatIds, String approvedAt)
			throws Exception {
		String orderId = holdAndPrepare(memberId, scheduleId, requestId, seatIds);
		given(toss.confirm(anyString(), anyString(), anyInt()))
			.willAnswer(inv -> tossPayment(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), approvedAt));
		confirm(memberId, orderId).andExpect(status().isOk());
		return orderId;
	}

	private String holdAndPrepare(long memberId, long scheduleId, String requestId, String seatIds) throws Exception {
		// 예매가 끝나면 입장 명단에서 빠지므로, 좌석을 잡기 전에 매번 입장시킨다.
		AdmissionTestHelper.admit(redis, scheduleId, memberId);
		mvc.perform(post("/api/schedules/{id}/holds", scheduleId).header("X-Member-Id", memberId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"requestId\": \"" + requestId + "\", \"seatIds\": " + seatIds + "}"))
			.andExpect(status().isCreated());
		String body = mvc.perform(post("/api/payments").header("X-Member-Id", memberId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"requestId\": \"" + requestId + "\"}"))
			.andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.orderId");
	}

	private ResultActions confirm(long memberId, String orderId) throws Exception {
		int amount = jdbc.queryForObject("SELECT amount FROM payment WHERE order_id = ?", Integer.class, orderId);
		return mvc.perform(post("/api/payments/confirm").header("X-Member-Id", memberId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"paymentKey\": \"pk-" + orderId + "\", \"orderId\": \"" + orderId + "\", \"amount\": " + amount
					+ "}"));
	}

	private static TossPayment tossPayment(String paymentKey, String orderId, int amount, String approvedAt) {
		return new TossPayment(paymentKey, orderId, "DONE", amount, amount, OffsetDateTime.parse(approvedAt));
	}

	// 토스의 시각을 서버 시간대의 시각으로 바꾼다. DB와 응답에는 이 시각이 들어간다.
	private static String serverTime(String tossTime) {
		return OffsetDateTime.parse(tossTime).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime().toString();
	}

	private long reservationCount(String orderId) {
		return jdbc.queryForObject(
				"SELECT COUNT(*) FROM reservation r JOIN payment p ON p.id = r.payment_id WHERE p.order_id = ?",
				Long.class, orderId);
	}

	private String paymentStatus(String orderId) {
		return jdbc.queryForObject("SELECT status FROM payment WHERE order_id = ?", String.class, orderId);
	}

}
