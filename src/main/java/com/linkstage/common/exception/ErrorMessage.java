package com.linkstage.common.exception;

// 상황별 오류 문구. ErrorCode의 기본 문구 대신 BusinessException에 넘긴다.
// 문구를 한곳에 모아 같은 상황에서 같은 문구를 쓰게 한다. 새 문구도 여기에 더한다.
public final class ErrorMessage {

	// 회차. 두 문구는 ": "로 끝난다. 뒤에 회차 번호를 붙여 쓴다.
	public static final String SCHEDULE_NOT_FOUND = "회차를 찾을 수 없습니다: ";

	public static final String SCHEDULE_NOT_ON_SALE = "판매 중인 회차가 아닙니다: ";

	// 회원
	public static final String MEMBER_ID_NOT_NUMBER = "회원 번호가 숫자가 아닙니다.";

	// 대기열
	public static final String QUEUE_DISABLED = "대기열이 꺼져 있습니다.";

	public static final String NOT_IN_QUEUE = "줄 서 있지 않습니다.";

	// 좌석 선점
	public static final String SEAT_DUPLICATED = "같은 좌석이 두 번 들어 있습니다.";

	public static final String SEAT_NOT_IN_SCHEDULE = "이 회차에 없는 좌석이 있습니다.";

	public static final String REQUEST_ID_USED = "이미 사용된 requestId입니다.";

	public static final String REQUEST_CONTENT_MISMATCH = "이미 다른 좌석으로 보낸 요청입니다. 좌석을 다시 골라 주세요.";

	public static final String HOLD_NOT_FOUND = "선점을 찾을 수 없습니다.";

	public static final String HOLD_RELEASED = "좌석이 풀렸습니다.";

	public static final String PAID_HOLD_NOT_RELEASABLE = "결제가 끝난 좌석은 풀 수 없습니다.";

	// 결제
	// 결제 준비의 회차 없음은 회차 번호를 붙이지 않는다. 문구를 옮기면서 응답을 바꾸지 않으려고 따로 둔다.
	public static final String PAYMENT_SCHEDULE_NOT_FOUND = "회차를 찾을 수 없습니다.";

	public static final String PAYMENT_NOT_FOUND = "결제를 찾을 수 없습니다.";

	public static final String PAYMENT_AMOUNT_MISMATCH = "결제 금액이 맞지 않습니다.";

	public static final String TOSS_PAYMENT_MISMATCH = "결제 정보가 주문과 맞지 않습니다.";

	public static final String PAYMENT_CANCELED_HOLD_EXPIRED = "좌석이 만료되어 결제를 취소했습니다.";

	public static final String PAYMENT_CANCELED_CONFIRM_FAILED = "예매를 확정하지 못해 결제를 취소했습니다.";

	// 이미 취소로 적힌 결제로 결제 준비나 승인을 다시 부를 때. 환불이 끝났는지 모르므로 취소했다고 말하지 않는다.
	public static final String PAYMENT_ALREADY_CANCELED = "예매를 확정하지 못한 결제입니다. 좌석을 다시 골라 주세요.";

	private ErrorMessage() {
	}

}
