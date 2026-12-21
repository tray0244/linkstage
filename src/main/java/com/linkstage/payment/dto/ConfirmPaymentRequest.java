package com.linkstage.payment.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

// 토스 결제창이 성공 주소로 돌려준 값. 길이는 토스 규칙 (paymentKey 최대 200자, orderId 최대 64자).
public record ConfirmPaymentRequest(@NotBlank @Size(max = 200) String paymentKey,
		@NotBlank @Size(max = 64) String orderId, @NotNull @Positive Integer amount) {
}
