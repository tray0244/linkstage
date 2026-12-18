package com.linkstage.payment.service;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.linkstage.payment.entity.Payment;
import com.linkstage.payment.repository.PaymentRepository;
import com.linkstage.seat.service.HoldLocker;

import lombok.RequiredArgsConstructor;

// 결제의 DB 저장만 맡는다. PaymentService와 다른 클래스에 둔 이유:
// 같은 클래스 안에서 @Transactional 메서드를 부르면 트랜잭션이 걸리지 않는다.
@Component
@RequiredArgsConstructor
class PaymentRecorder {

	private final PaymentRepository paymentRepository;

	private final HoldLocker holdLocker;

	// 저장 전에 선점 행을 잠그고 HOLDING인지 다시 본다. 선점 확인 뒤 좌석 풀기가 먼저 끝났으면
	// 풀린 선점에 READY 결제가 남기 때문이다. 잠그는 순서는 좌석 풀기와 같은 hold_group → payment다.
	// saveAndFlush: INSERT를 바로 실행한다. 중복 키 오류가 이 메서드 안에서 나게 하려는 것이다.
	@Transactional
	public Payment save(Payment payment) {
		holdLocker.lockHolding(payment.getHoldGroupId());
		return paymentRepository.saveAndFlush(payment);
	}

}
