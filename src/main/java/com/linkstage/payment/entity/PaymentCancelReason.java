package com.linkstage.payment.entity;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

// 토스 승인 뒤에 우리가 결제를 취소한 이유. 이름은 payment.fail_reason에 적고, 문구는 토스 취소 요청의 cancelReason으로 보낸다.
@Getter
@RequiredArgsConstructor
public enum PaymentCancelReason {

	// 토스 승인 사이에 선점이 끝나 confirm.lua가 실패함
	HOLD_EXPIRED("좌석 만료로 자동 취소"),

	// DB 확정이 실패했거나 Redis 오류가 남. 대사 배치가 찾은, 예매 없이 돈만 나간 결제도 여기다.
	CONFIRM_FAILED("예매 확정 실패로 자동 취소");

	private final String tossCancelReason;

}
