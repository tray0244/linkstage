package com.linkstage.payment.client;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.linkstage.common.config.TossProperties;

import lombok.RequiredArgsConstructor;

// 토스 결제 승인·조회·취소 API를 부른다. DB 트랜잭션 밖에서 불러야 한다 (토스 응답을 기다리는 동안 DB 연결을 잡지 않게).
@Component
@RequiredArgsConstructor
public class TossPaymentClient {

	private static final String ALREADY_CANCELED = "ALREADY_CANCELED_PAYMENT";

	private static final String NOT_FOUND = "NOT_FOUND_PAYMENT";

	private final RestClient tossRestClient;

	private final TossProperties tossProperties;

	// Idempotency-Key는 paymentKey다. 같은 승인이 두 번 가도 토스는 첫 응답을 그대로 준다 (결정 "토스 멱등키는 paymentKey").
	public TossPayment confirm(String paymentKey, String orderId, int amount) {
		return send(tossRestClient.post()
			.uri("/v1/payments/confirm")
			.header("Idempotency-Key", paymentKey)
			.contentType(MediaType.APPLICATION_JSON)
			.body(new ConfirmBody(paymentKey, orderId, amount)));
	}

	// 결제의 지금 상태를 읽는다. 승인 결과를 모를 때 쓴다.
	public TossPayment find(String paymentKey) {
		return send(tossRestClient.get().uri("/v1/payments/{paymentKey}", paymentKey));
	}

	// 주문 번호로 결제의 지금 상태를 읽는다. 토스에 결제가 없으면 비어 있다. 대사 배치가 쓴다.
	// 서버가 승인 결과를 받지 못한 결제는 paymentKey가 우리 DB에 없어서 주문 번호로 찾는다.
	public Optional<TossPayment> findByOrderId(String orderId) {
		try {
			return Optional.of(send(tossRestClient.get().uri("/v1/payments/orders/{orderId}", orderId)));
		}
		catch (TossPaymentException e) {
			if (NOT_FOUND.equals(e.getCode())) {
				return Optional.empty();
			}
			throw e;
		}
	}

	// 결제 전액을 취소한다 (cancelAmount를 보내지 않으면 전액이다). 이미 취소된 결제면 성공으로 본다.
	public void cancel(String paymentKey, String cancelReason) {
		try {
			send(tossRestClient.post()
				.uri("/v1/payments/{paymentKey}/cancel", paymentKey)
				.header("Idempotency-Key", paymentKey)
				.contentType(MediaType.APPLICATION_JSON)
				.body(new CancelBody(cancelReason)));
		}
		catch (TossPaymentException e) {
			if (!ALREADY_CANCELED.equals(e.getCode())) {
				throw e;
			}
		}
	}

	private TossPayment send(RestClient.RequestHeadersSpec<?> request) {
		String authorization = basicAuthorization();
		try {
			TossPayment payment = request.header(HttpHeaders.AUTHORIZATION, authorization).exchange((req, response) -> {
				int status = response.getStatusCode().value();
				if (response.getStatusCode().isError()) {
					TossError error = readError(response);
					throw new TossPaymentException(TossErrorType.of(status, error.code()), error.code(),
							error.message(), null);
				}
				return response.bodyTo(TossPayment.class);
			});
			// 주문이나 금액이 없으면 우리 결제의 응답인지 비교할 수 없다. 결과를 모르는 것으로 본다.
			if (payment == null || payment.orderId() == null || payment.totalAmount() == null) {
				throw new TossPaymentException(TossErrorType.UNKNOWN_RESULT, null, "토스 성공 응답의 본문이 비었거나 orderId나 금액이 없습니다.", null);
			}
			return payment;
		}
		catch (ResourceAccessException e) {
			// 연결 실패나 응답 시간 초과. 토스에서 처리됐을 수 있다.
			throw new TossPaymentException(TossErrorType.UNKNOWN_RESULT, null, e.getMessage(), e);
		}
		catch (RestClientException e) {
			// 성공 응답의 본문을 읽지 못함. 토스에서는 승인됐을 수 있다.
			throw new TossPaymentException(TossErrorType.UNKNOWN_RESULT, null, e.getMessage(), e);
		}
	}

	// 시크릿 키 뒤에 ':'을 붙여 base64로 바꾼다 (토스 인증 문서). 키 값은 로그나 예외에 넣지 않는다.
	private String basicAuthorization() {
		String secretKey = tossProperties.secretKey();
		if (secretKey == null || secretKey.isBlank()) {
			throw new TossPaymentException(TossErrorType.SERVER_ERROR, null, "토스 시크릿 키가 없습니다.", null);
		}
		String encoded = Base64.getEncoder().encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
		return "Basic " + encoded;
	}

	// 오류 본문을 읽지 못하면 코드 없이 둔다. 4xx면 SERVER_ERROR, 5xx면 UNKNOWN_RESULT가 된다.
	private static TossError readError(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) {
		try {
			TossError error = response.bodyTo(TossError.class);
			return error == null ? new TossError(null, null) : error;
		}
		catch (RuntimeException e) {
			return new TossError(null, null);
		}
	}

	record ConfirmBody(String paymentKey, String orderId, int amount) {
	}

	record CancelBody(String cancelReason) {
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	record TossError(String code, String message) {
	}

}
