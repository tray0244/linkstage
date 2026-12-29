package com.linkstage.payment.service;

import java.util.Objects;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.entity.Payment;
import com.linkstage.payment.entity.PaymentCancelReason;
import com.linkstage.payment.entity.PaymentStatus;
import com.linkstage.payment.entity.ReconcileResult;
import com.linkstage.payment.repository.PaymentRepository;
import com.linkstage.reservation.entity.ReservationStatus;
import com.linkstage.reservation.repository.ReservationRepository;
import com.linkstage.seat.service.SeatHoldService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// 대사. 결제 하나를 토스와 비교해서, 돈이 나갔는데 예매가 없으면 환불하고 돈이 나가지 않았으면 닫는다.
// 확인을 끝냈으면 결과를 결제에 적는다. 끝내지 못했으면 적지 않고, 다음 배치가 다시 본다.
// 이 클래스에는 트랜잭션을 걸지 않는다. 토스를 기다리는 동안 DB 연결을 잡지 않게 하려는 것이다.
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentReconciler {

	// 토스에 이 주문의 결제가 없을 때 토스 상태 대신 쓰는 이름
	private static final String NOT_FOUND = "NOT_FOUND";

	private final PaymentRepository paymentRepository;

	private final PaymentRecorder paymentRecorder;

	private final ReservationRepository reservationRepository;

	private final TossPaymentClient tossPaymentClient;

	private final SeatHoldService seatHoldService;

	// 확인을 끝냈으면 결과를 주고, 다음 배치가 다시 봐야 하면 비어 있다.
	public Optional<ReconcileResult> reconcile(Payment payment) {
		TossPayment toss = tossPaymentClient.findByOrderId(payment.getOrderId())
			.orElseGet(() -> new TossPayment(null, payment.getOrderId(), NOT_FOUND, null, null, null));
		boolean reserved = reservationRepository.existsByPaymentIdAndStatus(payment.getId(), ReservationStatus.CONFIRMED);
		Optional<ReconcileResult> result = reserved ? checkReserved(payment, toss) : settleUnreserved(payment, toss);
		result.ifPresent(r -> paymentRecorder.markReconciled(payment.getId(), r));
		return result;
	}

	// 예매가 있는 결제. 어긋났어도 예매와 결제를 바꾸지 않고 로그만 남긴다.
	private Optional<ReconcileResult> checkReserved(Payment payment, TossPayment toss) {
		String status = String.valueOf(toss.status());
		if (status.equals("DONE") && sameAmount(payment, toss)) {
			return Optional.of(ReconcileResult.MATCHED);
		}
		if (status.equals("CANCELED") || status.equals("PARTIAL_CANCELED")) {
			log.error("토스에서 환불됐는데 예매가 남음, 확인 필요: orderId={}, paymentKey={}, status={}", payment.getOrderId(),
					toss.paymentKey(), status);
			return Optional.of(ReconcileResult.RESERVATION_REMAINS);
		}
		// 금액이 같은 DONE일 때만 예매를 만들어서 우리 서버에서는 생기지 않는다. 원인을 고칠 때까지 배치마다 한 줄 남는다.
		log.error("예매가 있는데 토스에서 돈이 나가지 않았거나 금액이 다름, 확인 필요: orderId={}, status={}, amount={}, 토스 amount={}",
				payment.getOrderId(), status, payment.getAmount(), toss.totalAmount());
		return Optional.empty();
	}

	private Optional<ReconcileResult> settleUnreserved(Payment payment, TossPayment toss) {
		return switch (String.valueOf(toss.status())) {
			case "DONE" -> refund(payment, toss);
			case "CANCELED" -> recordRefunded(payment, toss);
			// 일부만 환불된 결제는 남은 돈을 환불한다. 나눠서 모두 환불했으면 상태는 그대로이고 남은 돈이 0이다.
			case "PARTIAL_CANCELED" -> Objects.equals(toss.balanceAmount(), 0) ? recordRefunded(payment, toss)
					: refund(payment, toss);
			// IN_PROGRESS는 인증만 하고 나간 결제다. 샌드박스에서 하루가 지나도 그대로라 기다리지 않는다.
			// 결제를 닫으면 서버가 토스 승인을 부르지 않으므로 나중에 돈이 나가지 않는다.
			case NOT_FOUND, "READY", "IN_PROGRESS", "ABORTED", "EXPIRED" -> close(payment, toss);
			// WAITING_FOR_DEPOSIT(입금 전)과 모르는 상태. 나중에 돈이 나갈 수 있어 다시 본다.
			default -> Optional.empty();
		};
	}

	// 돈이 나갔는데 예매가 없다. PaymentCompensator처럼 CANCELED를 먼저 적는다. 그래야 겹친 승인이 예매를 만들지 못한다.
	private Optional<ReconcileResult> refund(Payment payment, TossPayment toss) {
		if (!sameAmount(payment, toss)) {
			log.error("토스 금액이 우리 금액과 다름, 예매가 없어 환불을 요청함: orderId={}, amount={}, 토스 amount={}", payment.getOrderId(),
					payment.getAmount(), toss.totalAmount());
		}
		Optional<PaymentCancelReason> reason = markCanceled(payment, toss);
		if (reason.isEmpty()) {
			return Optional.empty();
		}
		boolean refunded = cancelAtToss(payment, toss, reason.get());
		// 환불을 끝내지 못했어도 좌석은 푼다. CANCELED인 결제로는 예매가 생기지 않는다.
		seatHoldService.expireUnreserved(payment.getHoldGroupId());
		return refunded ? Optional.of(ReconcileResult.REFUNDED) : Optional.empty();
	}

	// 토스에서는 이미 환불됐다. 우리 DB에도 CANCELED로 적어야 같은 승인을 다시 불러도 예매가 생기지 않는다.
	private Optional<ReconcileResult> recordRefunded(Payment payment, TossPayment toss) {
		if (markCanceled(payment, toss).isEmpty()) {
			return Optional.empty();
		}
		seatHoldService.expireUnreserved(payment.getHoldGroupId());
		return Optional.of(ReconcileResult.MATCHED);
	}

	// 돈이 나가지 않았다. 선점을 만료로 적으면 READY 결제도 함께 닫힌다.
	private Optional<ReconcileResult> close(Payment payment, TossPayment toss) {
		if (!seatHoldService.expireUnreserved(payment.getHoldGroupId())) {
			return Optional.empty();
		}
		// CANCELED는 토스가 승인한 뒤에만 적는다. 환불이 끝났는지 알 수 없어 끝내지 않는다.
		if (paymentRepository.findById(payment.getId()).orElseThrow().getStatus() == PaymentStatus.CANCELED) {
			log.error("취소로 적힌 결제인데 토스에서 돈이 나가지 않음, 확인 필요: orderId={}, 토스 paymentKey={}, status={}",
					payment.getOrderId(), toss.paymentKey(), toss.status());
			return Optional.empty();
		}
		return Optional.of(ReconcileResult.MATCHED);
	}

	// 결제를 CANCELED로 적고 취소 이유를 준다. 그 사이에 같은 승인이 예매를 확정했으면 비어 있다.
	private Optional<PaymentCancelReason> markCanceled(Payment payment, TossPayment toss) {
		if (paymentRecorder.markCanceled(payment.getId(), toss.paymentKey(), PaymentCancelReason.CONFIRM_FAILED)) {
			return Optional.of(PaymentCancelReason.CONFIRM_FAILED);
		}
		Payment current = paymentRepository.findById(payment.getId()).orElseThrow();
		if (current.getStatus() == PaymentStatus.APPROVED) {
			log.warn("대사하는 사이에 결제가 승인됨, 다음 배치가 다시 봄: orderId={}", payment.getOrderId());
			return Optional.empty();
		}
		// 이미 CANCELED다. 전에 적은 이유를 다시 쓴다. 멱등키가 같은데 이유가 다르면 토스가 거절한다.
		// 사람이 직접 CANCELED로 바꿨으면 이유가 없다.
		return Optional.of(current.getFailReason() == null ? PaymentCancelReason.CONFIRM_FAILED
				: PaymentCancelReason.valueOf(current.getFailReason()));
	}

	private boolean cancelAtToss(Payment payment, TossPayment toss, PaymentCancelReason reason) {
		try {
			tossPaymentClient.cancel(toss.paymentKey(), reason.getTossCancelReason());
			log.warn("돈이 나갔는데 예매가 없어 환불함: orderId={}, paymentKey={}", payment.getOrderId(), toss.paymentKey());
			return true;
		}
		catch (RuntimeException e) {
			log.error("토스 취소 실패, 다음 배치가 다시 환불함: orderId={}, paymentKey={}", payment.getOrderId(), toss.paymentKey(), e);
			return false;
		}
	}

	private static boolean sameAmount(Payment payment, TossPayment toss) {
		return Objects.equals(payment.getAmount(), toss.totalAmount());
	}

}
