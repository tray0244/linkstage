package com.linkstage.payment.service;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.linkstage.payment.repository.PaymentRepository;

import lombok.RequiredArgsConstructor;

// 선점이 풀리거나 만료될 때 그 선점의 READY 결제를 닫는다. 좌석 패키지의 HoldRecorder가 부른다.
// 선점 상태를 바꾸는 트랜잭션 안에서만 돈다. 따로 돌면 선점만 바뀌고 결제는 READY로 남을 수 있다.
@Component
@RequiredArgsConstructor
public class PaymentCloser {

	private final PaymentRepository paymentRepository;

	@Transactional(propagation = Propagation.MANDATORY)
	public void closeReady(Long holdGroupId) {
		paymentRepository.closeIfReady(holdGroupId);
	}

}
