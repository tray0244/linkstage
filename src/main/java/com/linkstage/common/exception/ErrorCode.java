package com.linkstage.common.exception;

import org.springframework.http.HttpStatus;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

// API 오류 코드. docs/API명세서.md "오류 코드" 표와 같게 유지한다.
@Getter
@RequiredArgsConstructor
public enum ErrorCode {

	// 결제 승인: 토스에서 결제가 아직 끝나지 않았거나, 조회해도 결과를 모르거나, 환불을 끝내지 못했다. 오류는 아니지만 응답 형식을 오류와 같게 둔다.
	PAYMENT_PENDING(HttpStatus.ACCEPTED, "결제 결과를 확인하고 있습니다. 잠시 뒤 예매 목록에서 확인해 주세요. 예매가 없으면 결제 금액은 자동으로 환불됩니다."),
	INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 값이 잘못되었습니다."),
	TOO_MANY_SEATS(HttpStatus.BAD_REQUEST, "한 번에 잡을 수 있는 좌석 수를 넘었습니다."),
	UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "회원 번호가 없습니다."),
	PAYMENT_REJECTED(HttpStatus.PAYMENT_REQUIRED, "결제가 거절되었습니다."),
	ENTRY_REQUIRED(HttpStatus.FORBIDDEN, "대기열에서 입장해주세요."),
	NOT_FOUND(HttpStatus.NOT_FOUND, "찾을 수 없습니다."),
	SEAT_UNAVAILABLE(HttpStatus.CONFLICT, "이미 잡힌 좌석이 있습니다."),
	HOLD_EXPIRED(HttpStatus.CONFLICT, "좌석이 만료되었습니다."),
	ALREADY_PAID(HttpStatus.CONFLICT, "이미 결제가 완료되었습니다."),
	NOT_ON_SALE(HttpStatus.CONFLICT, "판매 중인 회차가 아닙니다."),
	SALES_CLOSED(HttpStatus.CONFLICT, "예매가 끝났습니다."),
	NOT_CANCELABLE(HttpStatus.CONFLICT, "취소할 수 없는 예매입니다."),
	PAYMENT_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "결제를 처리하지 못했습니다. 잠시 후 다시 시도해 주세요.");

	private final HttpStatus status;

	private final String defaultMessage;

}
