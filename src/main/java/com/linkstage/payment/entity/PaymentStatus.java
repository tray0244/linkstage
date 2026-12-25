package com.linkstage.payment.entity;

public enum PaymentStatus {

	READY,

	// 결제 전에 선점이 풀리거나 만료되어 닫힘. 이 결제로는 승인하지 않는다.
	CLOSED,

	// 토스 승인과 예매 확정이 끝남
	APPROVED,

	// 토스 승인 뒤에 예매를 확정하지 못해 우리가 취소함. 이유는 fail_reason에 적는다 (PaymentCancelReason).
	CANCELED

}
