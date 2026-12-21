package com.linkstage.payment.entity;

// 환불한 결제의 상태(CANCELED)는 결제 승인의 실패 처리를 만들 때 더한다.
public enum PaymentStatus {

	READY,

	// 결제 전에 선점이 풀리거나 만료되어 닫힘. 이 결제로는 승인하지 않는다.
	CLOSED,

	// 토스 승인과 예매 확정이 끝남
	APPROVED

}
