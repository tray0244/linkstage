package com.linkstage.payment.client;

import lombok.Getter;

// 토스 호출이 성공하지 못했다. code는 토스가 준 값이고, 응답을 못 받았으면 null이다.
// tossMessage는 토스가 준 문구다. 응답이 없거나 읽지 못했으면 우리 쪽 설명이 들어간다.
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
