package com.linkstage.payment.client;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.linkstage.common.config.TossProperties;

import lombok.RequiredArgsConstructor;

// 토스 결제 승인 API를 부른다. DB 트랜잭션 밖에서 불러야 한다 (토스 응답을 기다리는 동안 DB 연결을 잡지 않게).
@Component
@RequiredArgsConstructor
public class TossPaymentClient {

	private final RestClient tossRestClient;

	private final TossProperties tossProperties;

	// Idempotency-Key는 paymentKey다. 같은 승인이 두 번 가도 토스는 첫 응답을 그대로 준다 (결정 "토스 멱등키는 paymentKey").
	public TossPayment confirm(String paymentKey, String orderId, int amount) {
		String authorization = basicAuthorization();
		try {
			return tossRestClient.post()
				.uri("/v1/payments/confirm")
				.header(HttpHeaders.AUTHORIZATION, authorization)
				.header("Idempotency-Key", paymentKey)
				.contentType(MediaType.APPLICATION_JSON)
				.body(new ConfirmBody(paymentKey, orderId, amount))
				.exchange((request, response) -> {
					int status = response.getStatusCode().value();
					if (response.getStatusCode().isError()) {
						TossError error = readError(response);
						throw new TossPaymentException(TossErrorType.of(status, error.code()), error.code(),
								error.message(), null);
					}
					return response.bodyTo(TossPayment.class);
				});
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

	@JsonIgnoreProperties(ignoreUnknown = true)
	record TossError(String code, String message) {
	}

}
