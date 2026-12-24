package com.linkstage.payment.client;

import java.util.Set;

// 토스 승인 오류를 우리 응답 묶음으로 나눈다 (docs/API명세서.md "결제 승인 확인"의 토스 오류 표).
public enum TossErrorType {

	// 사용자 쪽 문제. 다른 카드로 다시 결제하면 된다 (402).
	REJECTED,

	// 같은 멱등키의 첫 요청을 토스가 아직 처리 중이다 (202).
	PROCESSING,

	// 우리 서버 문제 (500). 목록에 없는 4xx 코드도 여기다. 새 코드가 생기면 로그에서 보인다.
	SERVER_ERROR,

	// 응답을 못 받았거나, 5xx이거나, 이미 처리됐거나 중복된 요청이라고 했다. 조회해야 결과를 안다.
	UNKNOWN_RESULT;

	private static final Set<String> REJECTED_CODES = Set.of("REJECT_CARD_PAYMENT", "REJECT_ACCOUNT_PAYMENT",
			"REJECT_CARD_COMPANY", "INVALID_REJECT_CARD", "INVALID_STOPPED_CARD", "INVALID_CARD_EXPIRATION",
			"INVALID_CARD_NUMBER", "INVALID_CARD_LOST_OR_STOLEN", "INVALID_PASSWORD", "EXCEED_MAX_CARD_INSTALLMENT_PLAN",
			"EXCEED_MAX_DAILY_PAYMENT_COUNT", "EXCEED_MAX_PAYMENT_AMOUNT", "EXCEED_MAX_ONE_DAY_WITHDRAW_AMOUNT",
			"EXCEED_MAX_ONE_TIME_WITHDRAW_AMOUNT", "EXCEED_MAX_AMOUNT", "EXCEED_MAX_MONTHLY_PAYMENT_AMOUNT",
			"EXCEED_MAX_AUTH_COUNT", "EXCEED_MAX_ONE_DAY_AMOUNT", "NOT_SUPPORTED_INSTALLMENT_PLAN_CARD_OR_MERCHANT",
			"INVALID_CARD_INSTALLMENT_PLAN", "NOT_SUPPORTED_MONTHLY_INSTALLMENT_PLAN", "NOT_ALLOWED_POINT_USE",
			"RESTRICTED_TRANSFER_ACCOUNT", "INVALID_ACCOUNT_INFO_RE_REGISTER", "REJECT_TOSSPAY_INVALID_ACCOUNT",
			"NOT_AVAILABLE_BANK", "NOT_AVAILABLE_PAYMENT", "FDS_ERROR", "CARD_PROCESSING_ERROR", "PROVIDER_ERROR",
			"NOT_FOUND_PAYMENT_SESSION");

	private static final Set<String> PROCESSING_CODES = Set.of("IDEMPOTENT_REQUEST_PROCESSING",
			"ALREADY_PROCESSING_REQUEST");

	// 같은 결제의 앞선 승인이 성공했을 수 있다. 이 코드만으로는 결과를 알 수 없어 조회한다.
	private static final Set<String> UNKNOWN_RESULT_CODES = Set.of("ALREADY_PROCESSED_PAYMENT", "DUPLICATED_REQUEST");

	static TossErrorType of(int httpStatus, String code) {
		if (httpStatus >= 500 || (code != null && UNKNOWN_RESULT_CODES.contains(code))) {
			return UNKNOWN_RESULT;
		}
		if (code != null && REJECTED_CODES.contains(code)) {
			return REJECTED;
		}
		if (code != null && PROCESSING_CODES.contains(code)) {
			return PROCESSING;
		}
		return SERVER_ERROR;
	}

}
