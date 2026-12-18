package com.linkstage.payment.entity;

// 승인·실패·취소 상태는 그 단계를 만들 때 더한다.
public enum PaymentStatus {

	READY,

	// 결제 전에 선점이 풀리거나 만료되어 닫힘. 이 결제로는 승인하지 않는다.
	CLOSED

}
