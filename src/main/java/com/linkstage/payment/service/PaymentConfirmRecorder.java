package com.linkstage.payment.service;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.linkstage.payment.entity.Payment;
import com.linkstage.payment.repository.PaymentRepository;
import com.linkstage.reservation.entity.Reservation;
import com.linkstage.reservation.repository.ReservationRepository;
import com.linkstage.seat.entity.HoldGroup;
import com.linkstage.seat.service.HoldConfirmer;
import com.linkstage.show.repository.ScheduleSeatRepository;

import lombok.RequiredArgsConstructor;

// 결제 승인의 DB 확정만 맡는다. 토스 호출과 Redis는 이 트랜잭션 밖에서 한다 (PaymentConfirmService).
@Component
@RequiredArgsConstructor
class PaymentConfirmRecorder {

	private final HoldConfirmer holdConfirmer;

	private final ScheduleSeatRepository scheduleSeatRepository;

	private final PaymentRepository paymentRepository;

	private final ReservationRepository reservationRepository;

	// 잠그는 순서는 hold_group → seat_hold → schedule_seat → payment다. 결제 준비·좌석 풀기와 앞 순서를 맞춘다.
	// 선점이 HOLDING이 아니면 아무것도 바꾸지 않고 false다. 부른 쪽이 결제를 다시 읽어 답한다.
	// 결제가 READY가 아니거나 예매 저장이 실패하면 예외를 던져 모두 되돌린다.
	@Transactional
	public boolean confirm(Payment payment, HoldGroup hold, String paymentKey, LocalDateTime approvedAt) {
		if (!holdConfirmer.confirm(hold.getId())) {
			return false;
		}
		List<Long> scheduleSeatIds = hold.scheduleSeatIds();
		scheduleSeatRepository.markReserved(scheduleSeatIds);
		if (paymentRepository.approveIfReady(payment.getId(), paymentKey, approvedAt) == 0) {
			throw new IllegalStateException("READY가 아닌 결제를 승인하려 함: " + payment.getOrderId());
		}
		// saveAllAndFlush: INSERT를 바로 실행한다. active_seat_uk 위반이 이 트랜잭션 안에서 나게 하려는 것이다.
		reservationRepository.saveAllAndFlush(scheduleSeatIds.stream()
			.map(id -> Reservation.confirmed(payment.getMemberId(), id, hold.getId(), payment.getId(), approvedAt))
			.toList());
		return true;
	}

}
