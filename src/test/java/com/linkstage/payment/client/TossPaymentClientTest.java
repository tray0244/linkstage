package com.linkstage.payment.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.linkstage.common.config.TossProperties;

// 토스 대신 답하는 서버(MockRestServiceServer)로 요청 모양과 오류 나누기를 본다. 진짜 토스는 부르지 않는다.
class TossPaymentClientTest {

	static final String BASE_URL = "https://toss.test";

	static final String SECRET_KEY = "test_sk_dummy";

	MockRestServiceServer server;

	TossPaymentClient client;

	@BeforeEach
	void setUp() {
		RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
		server = MockRestServiceServer.bindTo(builder).build();
		client = new TossPaymentClient(builder.build(), new TossProperties(SECRET_KEY, "test_ck_dummy"));
	}

	@Test
	void 승인_요청에_Basic_인증과_paymentKey_멱등키를_넣고_응답을_읽는다() {
		String expectedAuth = "Basic "
				+ Base64.getEncoder().encodeToString((SECRET_KEY + ":").getBytes(StandardCharsets.UTF_8));
		server.expect(requestTo(BASE_URL + "/v1/payments/confirm"))
			.andExpect(method(HttpMethod.POST))
			.andExpect(header("Authorization", expectedAuth))
			.andExpect(header("Idempotency-Key", "pk-1"))
			.andExpect(jsonPath("$.paymentKey").value("pk-1"))
			.andExpect(jsonPath("$.orderId").value("order-1"))
			.andExpect(jsonPath("$.amount").value(110000))
			.andRespond(withSuccess("""
					{"paymentKey":"pk-1","orderId":"order-1","status":"DONE","totalAmount":110000,
					 "approvedAt":"2026-12-20T10:15:30+09:00","method":"카드"}""", MediaType.APPLICATION_JSON));

		TossPayment payment = client.confirm("pk-1", "order-1", 110000);

		server.verify();
		assertThat(payment.status()).isEqualTo("DONE");
		assertThat(payment.totalAmount()).isEqualTo(110000);
		assertThat(payment.approvedAt()).isEqualTo(OffsetDateTime.parse("2026-12-20T10:15:30+09:00"));
	}

	@Test
	void 카드_거절은_REJECTED이고_토스_문구를_가진다() {
		respondError(HttpStatus.FORBIDDEN, "REJECT_CARD_PAYMENT", "한도초과 혹은 잔액부족으로 결제에 실패했습니다.");

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000)).isInstanceOfSatisfying(
				TossPaymentException.class, e -> {
					assertThat(e.getType()).isEqualTo(TossErrorType.REJECTED);
					assertThat(e.getCode()).isEqualTo("REJECT_CARD_PAYMENT");
					assertThat(e.getTossMessage()).isEqualTo("한도초과 혹은 잔액부족으로 결제에 실패했습니다.");
				});
	}

	@Test
	void 결제창_인증_뒤_10분이_지난_404도_REJECTED다() {
		respondError(HttpStatus.NOT_FOUND, "NOT_FOUND_PAYMENT_SESSION", "결제 시간이 만료되어 결제 진행 데이터가 존재하지 않습니다.");

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.REJECTED));
	}

	@Test
	void 같은_멱등키의_첫_요청이_처리_중이면_PROCESSING이다() {
		respondError(HttpStatus.CONFLICT, "IDEMPOTENT_REQUEST_PROCESSING", "이전 멱등 요청이 처리 중입니다.");

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.PROCESSING));
	}

	@Test
	void 시크릿_키가_틀리면_SERVER_ERROR다() {
		respondError(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED_KEY", "인증되지 않은 시크릿 키 혹은 클라이언트 키 입니다.");

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.SERVER_ERROR));
	}

	@Test
	void 목록에_없는_4xx_코드는_SERVER_ERROR다() {
		respondError(HttpStatus.BAD_REQUEST, "SOME_NEW_CODE", "새 오류");

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class, e -> {
				assertThat(e.getType()).isEqualTo(TossErrorType.SERVER_ERROR);
				assertThat(e.getCode()).isEqualTo("SOME_NEW_CODE");
			});
	}

	@Test
	void 토스_5xx는_UNKNOWN_RESULT다() {
		respondError(HttpStatus.INTERNAL_SERVER_ERROR, "FAILED_INTERNAL_SYSTEM_PROCESSING", "내부 시스템 처리 작업이 실패했습니다.");

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.UNKNOWN_RESULT));
	}

	@Test
	void 이미_처리된_결제라고_하면_UNKNOWN_RESULT다() {
		respondError(HttpStatus.BAD_REQUEST, "ALREADY_PROCESSED_PAYMENT", "이미 처리된 결제 입니다.");

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.UNKNOWN_RESULT));
	}

	@Test
	void 중복된_요청이라고_하면_UNKNOWN_RESULT다() {
		respondError(HttpStatus.BAD_REQUEST, "DUPLICATED_REQUEST", "중복된 요청입니다.");

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.UNKNOWN_RESULT));
	}

	@Test
	void 성공_응답의_본문이_비었으면_UNKNOWN_RESULT다() {
		server.expect(requestTo(BASE_URL + "/v1/payments/confirm")).andRespond(withSuccess());

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.UNKNOWN_RESULT));
	}

	@Test
	void 성공_응답에_orderId가_없으면_UNKNOWN_RESULT다() {
		server.expect(requestTo(BASE_URL + "/v1/payments/confirm"))
			.andRespond(withSuccess("{\"paymentKey\":\"pk-1\",\"status\":\"DONE\",\"totalAmount\":110000}",
					MediaType.APPLICATION_JSON));

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.UNKNOWN_RESULT));
	}

	@Test
	void 성공_응답에_금액이_없으면_UNKNOWN_RESULT다() {
		server.expect(requestTo(BASE_URL + "/v1/payments/confirm"))
			.andRespond(withSuccess("{\"paymentKey\":\"pk-1\",\"orderId\":\"order-1\",\"status\":\"DONE\"}",
					MediaType.APPLICATION_JSON));

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.UNKNOWN_RESULT));
	}

	@Test
	void 조회는_Basic_인증을_넣고_paymentKey로_결제를_읽는다() {
		String expectedAuth = "Basic "
				+ Base64.getEncoder().encodeToString((SECRET_KEY + ":").getBytes(StandardCharsets.UTF_8));
		server.expect(requestTo(BASE_URL + "/v1/payments/pk-1"))
			.andExpect(method(HttpMethod.GET))
			.andExpect(header("Authorization", expectedAuth))
			.andRespond(withSuccess("""
					{"paymentKey":"pk-1","orderId":"order-1","status":"IN_PROGRESS","totalAmount":110000,
					 "approvedAt":null}""", MediaType.APPLICATION_JSON));

		TossPayment payment = client.find("pk-1");

		server.verify();
		assertThat(payment).isEqualTo(new TossPayment("pk-1", "order-1", "IN_PROGRESS", 110000, null, null));
	}

	@Test
	void 조회가_실패하면_토스_코드를_가진_예외다() {
		server.expect(requestTo(BASE_URL + "/v1/payments/pk-1"))
			.andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
				.body("{\"code\":\"NOT_FOUND_PAYMENT\",\"message\":\"존재하지 않는 결제 정보 입니다.\"}"));

		assertThatThrownBy(() -> client.find("pk-1")).isInstanceOfSatisfying(TossPaymentException.class,
				e -> assertThat(e.getCode()).isEqualTo("NOT_FOUND_PAYMENT"));
	}

	@Test
	void 주문_번호로_조회하면_Basic_인증을_넣고_결제를_읽는다() {
		String expectedAuth = "Basic "
				+ Base64.getEncoder().encodeToString((SECRET_KEY + ":").getBytes(StandardCharsets.UTF_8));
		server.expect(requestTo(BASE_URL + "/v1/payments/orders/order-1"))
			.andExpect(method(HttpMethod.GET))
			.andExpect(header("Authorization", expectedAuth))
			.andRespond(withSuccess("""
					{"paymentKey":"pk-1","orderId":"order-1","status":"PARTIAL_CANCELED","totalAmount":110000,
					 "balanceAmount":109000,"approvedAt":null}""", MediaType.APPLICATION_JSON));

		assertThat(client.findByOrderId("order-1"))
			.contains(new TossPayment("pk-1", "order-1", "PARTIAL_CANCELED", 110000, 109000, null));

		server.verify();
	}

	@Test
	void 주문_번호로_조회했는데_토스에_결제가_없으면_비어_있다() {
		respondOrderError(HttpStatus.NOT_FOUND, "NOT_FOUND_PAYMENT", "존재하지 않는 결제 정보 입니다.");

		assertThat(client.findByOrderId("order-1")).isEmpty();

		server.verify();
	}

	// 결제가 없는 것으로 보면 대사 배치가 돈이 나간 결제를 닫아 버린다.
	@Test
	void 주문_번호_조회가_다른_이유로_실패하면_비어_있지_않고_예외다() {
		respondOrderError(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED_KEY", "인증되지 않은 시크릿 키 혹은 클라이언트 키 입니다.");

		assertThatThrownBy(() -> client.findByOrderId("order-1")).isInstanceOfSatisfying(TossPaymentException.class,
				e -> assertThat(e.getCode()).isEqualTo("UNAUTHORIZED_KEY"));
	}

	@Test
	void 취소_요청에_Basic_인증과_paymentKey_멱등키와_이유를_넣고_금액은_넣지_않는다() {
		String expectedAuth = "Basic "
				+ Base64.getEncoder().encodeToString((SECRET_KEY + ":").getBytes(StandardCharsets.UTF_8));
		server.expect(requestTo(BASE_URL + "/v1/payments/pk-1/cancel"))
			.andExpect(method(HttpMethod.POST))
			.andExpect(header("Authorization", expectedAuth))
			.andExpect(header("Idempotency-Key", "pk-1"))
			.andExpect(jsonPath("$.cancelReason").value("좌석 만료로 자동 취소"))
			.andExpect(jsonPath("$.cancelAmount").doesNotExist())
			.andRespond(withSuccess("""
					{"paymentKey":"pk-1","orderId":"order-1","status":"CANCELED","totalAmount":110000}""",
					MediaType.APPLICATION_JSON));

		client.cancel("pk-1", "좌석 만료로 자동 취소");

		server.verify();
	}

	@Test
	void 이미_취소된_결제라고_하면_취소_성공으로_본다() {
		respondCancelError(HttpStatus.BAD_REQUEST, "ALREADY_CANCELED_PAYMENT", "이미 취소된 결제 입니다.");

		assertThatCode(() -> client.cancel("pk-1", "좌석 만료로 자동 취소")).doesNotThrowAnyException();

		server.verify();
	}

	@Test
	void 취소가_실패하면_토스_코드를_가진_예외다() {
		respondCancelError(HttpStatus.FORBIDDEN, "NOT_CANCELABLE_PAYMENT", "취소 할 수 없는 결제 입니다.");

		assertThatThrownBy(() -> client.cancel("pk-1", "좌석 만료로 자동 취소")).isInstanceOfSatisfying(
				TossPaymentException.class, e -> assertThat(e.getCode()).isEqualTo("NOT_CANCELABLE_PAYMENT"));
	}

	@Test
	void 응답을_못_받으면_UNKNOWN_RESULT다() {
		server.expect(requestTo(BASE_URL + "/v1/payments/confirm"))
			.andRespond(withException(new SocketTimeoutException("read timed out")));

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.UNKNOWN_RESULT));
	}

	@Test
	void 성공_응답의_본문을_읽지_못하면_UNKNOWN_RESULT다() {
		server.expect(requestTo(BASE_URL + "/v1/payments/confirm"))
			.andRespond(withSuccess("<html>ok</html>", MediaType.TEXT_HTML));

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.UNKNOWN_RESULT));
	}

	@Test
	void 오류_본문을_읽지_못하면_코드_없이_SERVER_ERROR다() {
		server.expect(requestTo(BASE_URL + "/v1/payments/confirm"))
			.andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.TEXT_HTML).body("<html>bad</html>"));

		assertThatThrownBy(() -> client.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class, e -> {
				assertThat(e.getType()).isEqualTo(TossErrorType.SERVER_ERROR);
				assertThat(e.getCode()).isNull();
			});
	}

	@Test
	void 시크릿_키가_없으면_토스를_부르지_않고_SERVER_ERROR다() throws IOException {
		RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
		MockRestServiceServer noCallServer = MockRestServiceServer.bindTo(builder).build();
		TossPaymentClient noKeyClient = new TossPaymentClient(builder.build(), new TossProperties("", ""));

		assertThatThrownBy(() -> noKeyClient.confirm("pk-1", "order-1", 110000))
			.isInstanceOfSatisfying(TossPaymentException.class,
					e -> assertThat(e.getType()).isEqualTo(TossErrorType.SERVER_ERROR));
		// 기대한 요청이 없으므로, 요청이 하나라도 갔다면 verify가 실패한다.
		noCallServer.verify();
	}

	private void respondCancelError(HttpStatus status, String code, String message) {
		server.expect(requestTo(BASE_URL + "/v1/payments/pk-1/cancel"))
			.andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON)
				.body("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}"));
	}

	private void respondOrderError(HttpStatus status, String code, String message) {
		server.expect(requestTo(BASE_URL + "/v1/payments/orders/order-1"))
			.andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON)
				.body("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}"));
	}

	private void respondError(HttpStatus status, String code, String message) {
		server.expect(requestTo(BASE_URL + "/v1/payments/confirm"))
			.andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON)
				.body("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}"));
	}

}
