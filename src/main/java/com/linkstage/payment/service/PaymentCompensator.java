package com.linkstage.payment.service;

import org.springframework.stereotype.Component;

import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.common.exception.ErrorMessage;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.entity.Payment;
import com.linkstage.payment.entity.PaymentCancelReason;
import com.linkstage.payment.entity.PaymentStatus;
import com.linkstage.payment.repository.PaymentRepository;
import com.linkstage.seat.entity.HoldGroup;
import com.linkstage.seat.service.SeatHoldService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// 결제 승인 되돌리기. 토스 승인 뒤에 confirm.lua나 DB 확정이 실패했을 때 부른다.
// 순서는 DB에 CANCELED 적기 → 토스 취소 → RESERVED 지우기다. CANCELED를 먼저 적으면 같은 승인을 처리하던 다른 요청의 DB 확정이 실패한다.
// 토스부터 취소하면 그 요청이 예매를 확정해, 환불했는데 예매가 남을 수 있다.
// 이 클래스에는 트랜잭션을 걸지 않는다. 토스를 기다리는 동안 DB 연결을 잡지 않게 하려는 것이다.
@Slf4j
@Component
@RequiredArgsConstructor
class PaymentCompensator {

	private final PaymentRecorder paymentRecorder;

	private final PaymentRepository paymentRepository;

	private final TossPaymentClient tossPaymentClient;

	private final SeatHoldService seatHoldService;

	// 되돌렸으면 409를, 환불을 끝내지 못했으면 202를 던진다.
	// 같은 승인이 먼저 예매를 확정했으면 아무것도 되돌리지 않고 그냥 돌아온다. 부른 쪽이 처음과 같은 200을 준다.
	void compensate(Payment payment, HoldGroup hold, String paymentKey, PaymentCancelReason reason) {
		if (!markCanceled(payment, hold, paymentKey, reason)) {
			return;
		}
		boolean refunded = cancelAtToss(payment, paymentKey, reason);
		// 환불을 끝내지 못했어도 지운다. CANCELED인 결제로는 예매가 생기지 않아서, 남겨 두면 그 좌석을 팔 수 없다.
		deleteReserved(payment, hold);
		if (!refunded) {
			throw new BusinessException(ErrorCode.PAYMENT_PENDING);
		}
		log.warn("결제를 되돌림: orderId={}, paymentKey={}, reason={}", payment.getOrderId(), paymentKey, reason);
		throw new BusinessException(ErrorCode.HOLD_EXPIRED, switch (reason) {
			case HOLD_EXPIRED -> ErrorMessage.PAYMENT_CANCELED_HOLD_EXPIRED;
			case CONFIRM_FAILED -> ErrorMessage.PAYMENT_CANCELED_CONFIRM_FAILED;
		});
	}

	// CANCELED로 적었으면 true, 같은 승인이 먼저 예매를 확정했으면 false다.
	private boolean markCanceled(Payment payment, HoldGroup hold, String paymentKey, PaymentCancelReason reason) {
		PaymentStatus current;
		try {
			if (paymentRecorder.markCanceled(payment.getId(), paymentKey, reason)) {
				return true;
			}
			current = paymentRepository.findByOrderId(payment.getOrderId()).orElseThrow().getStatus();
		}
		catch (RuntimeException e) {
			// 다른 요청이 예매를 확정했는지 알 수 없다. 토스를 취소하면 환불했는데 예매가 남을 수 있어 부르지 않는다.
			// 사람이 환불부터 하면, 그 사이에 온 같은 승인이 돈 없이 예매를 확정할 수 있다. 그래서 CANCELED를 먼저 적게 안내한다.
			log.error("결제를 CANCELED로 적지 못함, 확인 필요 (APPROVED면 그대로 두고, 아니면 CANCELED로 먼저 바꾼 뒤 토스에서 환불하고 RESERVED 좌석 키를 지움): orderId={}, paymentKey={}, requestId={}",
					payment.getOrderId(), paymentKey, hold.getRequestId(), e);
			throw new BusinessException(ErrorCode.PAYMENT_PENDING);
		}
		if (current == PaymentStatus.APPROVED) {
			return false;
		}
		// 같은 승인을 처리한 다른 요청이 먼저 되돌렸다. 토스 취소는 그 요청이 한다.
		// RESERVED는 여기서도 지운다. 그 요청이 지운 뒤에 이 요청의 confirm.lua가 좌석을 확정했을 수 있다.
		deleteReserved(payment, hold);
		throw new BusinessException(ErrorCode.HOLD_EXPIRED, ErrorMessage.PAYMENT_ALREADY_CANCELED);
	}

	private boolean cancelAtToss(Payment payment, String paymentKey, PaymentCancelReason reason) {
		try {
			tossPaymentClient.cancel(paymentKey, reason.getTossCancelReason());
			return true;
		}
		catch (RuntimeException e) {
			log.error("토스 취소 실패, 환불 필요: orderId={}, paymentKey={}", payment.getOrderId(), paymentKey, e);
			return false;
		}
	}

	// 지우지 못해도 응답은 바꾸지 않는다. 응답은 환불이 끝났는지로 정한다.
	private void deleteReserved(Payment payment, HoldGroup hold) {
		try {
			seatHoldService.unconfirmSeats(hold);
		}
		catch (RuntimeException e) {
			log.error("RESERVED 좌석을 지우지 못함: orderId={}, requestId={}", payment.getOrderId(), hold.getRequestId(), e);
		}
	}

}
