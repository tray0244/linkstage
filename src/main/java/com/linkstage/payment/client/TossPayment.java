package com.linkstage.payment.client;

import java.time.OffsetDateTime;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

// 토스 승인 응답(Payment 객체) 중 우리가 쓰는 칸만 둔다. balanceAmount는 환불하고 남은 돈이다.
@JsonIgnoreProperties(ignoreUnknown = true)
public record TossPayment(String paymentKey, String orderId, String status, Integer totalAmount,
		Integer balanceAmount, OffsetDateTime approvedAt) {
}
