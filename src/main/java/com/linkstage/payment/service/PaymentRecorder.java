package com.linkstage.payment.service;

import java.time.LocalDateTime;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.linkstage.payment.entity.Payment;
import com.linkstage.payment.entity.PaymentCancelReason;
import com.linkstage.payment.entity.ReconcileResult;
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

	// READY나 CLOSED일 때만 CANCELED로 바꾸고, 바꿨으면 true를 준다.
	// false면 같은 승인을 처리한 다른 요청이 결제를 먼저 승인했거나 취소했다. 부른 쪽이 다시 읽어서 답한다.
	@Transactional
	public boolean markCanceled(Long paymentId, String paymentKey, PaymentCancelReason reason) {
		return paymentRepository.cancelIfReadyOrClosed(paymentId, paymentKey, reason.name()) > 0;
	}

	// 대사가 끝난 결제에 결과를 적는다. 적힌 결제는 다음 배치부터 보지 않는다.
	@Transactional
	public void markReconciled(Long paymentId, ReconcileResult result) {
		paymentRepository.markReconciled(paymentId, result, LocalDateTime.now());
	}

}
