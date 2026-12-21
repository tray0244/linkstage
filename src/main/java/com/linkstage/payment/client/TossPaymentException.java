package com.linkstage.payment.client;

import lombok.Getter;

// 토스 승인이 성공하지 못했다. code와 tossMessage는 토스가 준 값이고, 응답을 못 받았으면 null이다.
@Getter
public class TossPaymentException extends RuntimeException {

	private final TossErrorType type;

	private final String code;

	private final String tossMessage;

	public TossPaymentException(TossErrorType type, String code, String tossMessage, Throwable cause) {
		super(type + " " + code + ": " + tossMessage, cause);
		this.type = type;
		this.code = code;
		this.tossMessage = tossMessage;
	}

}
