package com.linkstage.payment.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.linkstage.common.auth.LoginMember;
import com.linkstage.payment.dto.ConfirmPaymentRequest;
import com.linkstage.payment.dto.ConfirmPaymentResponse;
import com.linkstage.payment.dto.PreparePaymentRequest;
import com.linkstage.payment.dto.PreparePaymentResponse;
import com.linkstage.payment.service.PaymentConfirmService;
import com.linkstage.payment.service.PaymentService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

@Tag(name = "결제", description = "잡은 좌석을 토스페이먼츠로 결제한다. X-Member-Id 헤더가 필요하다")
@RestController
@RequiredArgsConstructor
public class PaymentController {

	private final PaymentService paymentService;

	private final PaymentConfirmService paymentConfirmService;

	@Operation(summary = "결제 준비", description = "잡은 좌석의 주문 번호·금액·주문 이름을 준다. 이 값으로 토스 결제창을 연다. 같은 선점으로 다시 부르면 같은 결제를 준다. 성공하면 200, 선점이 없거나 남의 것이면 404 NOT_FOUND, 만료되거나 풀렸거나 예매를 확정하지 못해 취소한 결제면 409 HOLD_EXPIRED, 이미 결제가 끝났으면 409 ALREADY_PAID.")
	@PostMapping("/api/payments")
	public PreparePaymentResponse prepare(@LoginMember Long memberId, @Valid @RequestBody PreparePaymentRequest request) {
		return paymentService.prepare(memberId, request);
	}

	@Operation(summary = "결제 승인", description = "토스 결제창이 돌려준 paymentKey·orderId·amount로 토스 승인을 하고 예매를 확정한다. 이미 승인된 결제면 같은 200을 준다. 성공하면 200, 결제 결과를 아직 모르면 202 PAYMENT_PENDING, 금액이나 주문이 맞지 않으면 400 INVALID_REQUEST, 토스가 거절하면 402 PAYMENT_REJECTED, 결제가 없거나 남의 것이면 404 NOT_FOUND, 선점이 끝났거나 예매를 확정하지 못해 결제를 취소했으면 409 HOLD_EXPIRED, 우리 서버 문제면 500 PAYMENT_FAILED.")
	@PostMapping("/api/payments/confirm")
	public ConfirmPaymentResponse confirm(@LoginMember Long memberId,
			@Valid @RequestBody ConfirmPaymentRequest request) {
		return paymentConfirmService.confirm(memberId, request);
	}

}
