package com.linkstage.payment.service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.stereotype.Service;

import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.common.exception.ErrorMessage;
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.client.TossPaymentException;
import com.linkstage.payment.dto.ConfirmPaymentRequest;
import com.linkstage.payment.dto.ConfirmPaymentResponse;
import com.linkstage.payment.entity.Payment;
import com.linkstage.payment.entity.PaymentStatus;
import com.linkstage.payment.repository.PaymentRepository;
import com.linkstage.reservation.entity.Reservation;
import com.linkstage.reservation.repository.ReservationRepository;
import com.linkstage.seat.entity.HoldGroup;
import com.linkstage.seat.service.HoldLocker;
import com.linkstage.seat.service.SeatHoldService;
import com.linkstage.show.entity.Seat;
import com.linkstage.show.repository.ScheduleSeatRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// 결제 승인. 순서는 검증 → 토스 승인 → confirm.lua → DB 확정이다 (결정 "결제 승인 순서: 승인 먼저").
// 이 클래스에는 트랜잭션을 걸지 않는다. 토스를 기다리는 동안 DB 연결을 잡지 않게 하려는 것이다. DB 확정은 PaymentConfirmRecorder가 한다.
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentConfirmService {

	private static final String TOSS_DONE = "DONE";

	// 승인이 실패했거나, 만료됐거나, 승인 뒤 취소된 토스 상태. 이 결제로는 더 승인되지 않는다.
	private static final Set<String> TOSS_ENDED = Set.of("ABORTED", "EXPIRED", "CANCELED");

	private final PaymentRepository paymentRepository;

	private final SeatHoldService seatHoldService;

	private final TossPaymentClient tossPaymentClient;

	private final PaymentConfirmRecorder paymentConfirmRecorder;

	private final ReservationRepository reservationRepository;

	private final ScheduleSeatRepository scheduleSeatRepository;

	public ConfirmPaymentResponse confirm(Long memberId, ConfirmPaymentRequest request) {
		Payment payment = findMine(memberId, request.orderId());
		// 이미 승인된 결제면 토스를 다시 부르지 않고 처음과 같은 응답을 준다. 성공 페이지를 새로고침해도 오류가 나지 않게.
		if (payment.getStatus() == PaymentStatus.APPROVED) {
			return toResponse(payment);
		}
		if (payment.getStatus() == PaymentStatus.CLOSED) {
			// 좌석을 풀어 닫혔으면 "좌석이 풀렸습니다.", 만료로 닫혔으면 "좌석이 만료되었습니다."
			HoldLocker.throwIfNotHolding(seatHoldService.statusOf(payment.getHoldGroupId()));
			throw new BusinessException(ErrorCode.HOLD_EXPIRED);
		}
		if (payment.getAmount() != request.amount()) {
			throw new BusinessException(ErrorCode.INVALID_REQUEST, ErrorMessage.PAYMENT_AMOUNT_MISMATCH);
		}
		HoldGroup hold;
		try {
			hold = seatHoldService.getConfirmableHold(memberId, payment.getHoldGroupId());
		}
		catch (BusinessException e) {
			// 같은 승인이 먼저 확정을 끝냈으면 선점이 CONFIRMED라 ALREADY_PAID가 온다. 처음과 같은 응답을 준다.
			if (e.getErrorCode() == ErrorCode.ALREADY_PAID) {
				return approvedResponse(payment.getOrderId(), () -> e);
			}
			throw e;
		}

		TossPayment toss = approveAtToss(payment, request.paymentKey());

		if (!seatHoldService.confirmSeats(hold)) {
			throw unfinished("confirm.lua 실패", payment, request.paymentKey(), null);
		}
		boolean confirmed;
		try {
			confirmed = paymentConfirmRecorder.confirm(payment, hold, request.paymentKey(), approvedAt(toss));
		}
		catch (RuntimeException e) {
			throw unfinished("DB 확정 실패", payment, request.paymentKey(), e);
		}
		// 응답 만들기는 확정이 커밋된 뒤라 위의 catch 밖에 둔다. 여기서 실패해도 확정을 되돌리면 안 된다.
		if (confirmed) {
			return toResponse(payment);
		}
		// 선점이 HOLDING이 아니었다. 같은 승인이 먼저 확정했으면 그 결과를 준다.
		return approvedResponse(payment.getOrderId(),
				() -> unfinished("DB 확정 실패 (선점이 HOLDING이 아님)", payment, request.paymentKey(), null));
	}

	private Payment findMine(Long memberId, String orderId) {
		return paymentRepository.findByOrderId(orderId)
			.filter(p -> p.getMemberId().equals(memberId))
			.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.PAYMENT_NOT_FOUND));
	}

	// 토스에서 승인된 결제만 돌려준다. 비교와 상태 확인은 승인 응답과 조회 응답에 똑같이 한다.
	private TossPayment approveAtToss(Payment payment, String paymentKey) {
		TossPayment toss = confirmOrFind(payment, paymentKey);
		// 멱등키가 paymentKey라서, 다른 주문의 paymentKey를 보내면 토스가 그 주문의 승인 응답을 줄 수 있다.
		// 그 결제는 다른 주문의 것이므로 취소하지 않고 거절만 한다.
		if (!payment.getOrderId().equals(toss.orderId()) || !Objects.equals(payment.getAmount(), toss.totalAmount())) {
			log.warn("토스 결제가 우리 결제와 다름: orderId={}, amount={}, paymentKey={}, 토스 orderId={}, 토스 amount={}",
					payment.getOrderId(), payment.getAmount(), paymentKey, toss.orderId(), toss.totalAmount());
			throw new BusinessException(ErrorCode.INVALID_REQUEST, ErrorMessage.TOSS_PAYMENT_MISMATCH);
		}
		// 승인이 성공해도 상태를 본다. 가상계좌는 입금 전에도 승인이 성공하고, 상태가 WAITING_FOR_DEPOSIT이다.
		if (TOSS_DONE.equals(toss.status())) {
			return toss;
		}
		log.warn("토스 결제가 승인된 상태가 아님: orderId={}, paymentKey={}, status={}", payment.getOrderId(), paymentKey,
				toss.status());
		// IN_PROGRESS 같은 나머지 상태는 나중에 승인될 수 있다. 402를 주면 사용자가 다시 결제해 돈이 두 번 나갈 수 있다.
		throw new BusinessException(TOSS_ENDED.contains(String.valueOf(toss.status()))
				? ErrorCode.PAYMENT_REJECTED : ErrorCode.PAYMENT_PENDING);
	}

	private TossPayment confirmOrFind(Payment payment, String paymentKey) {
		try {
			return tossPaymentClient.confirm(paymentKey, payment.getOrderId(), payment.getAmount());
		}
		catch (TossPaymentException e) {
			return switch (e.getType()) {
				case REJECTED -> {
					// 결제는 READY로 둔다. 다른 카드로 다시 결제할 수 있다 (결정 "토스가 거절한 뒤 결제 기록: READY 그대로").
					log.info("토스 승인 거절: orderId={}, code={}, message={}", payment.getOrderId(), e.getCode(),
							e.getTossMessage());
					throw e.getTossMessage() == null ? new BusinessException(ErrorCode.PAYMENT_REJECTED)
							: new BusinessException(ErrorCode.PAYMENT_REJECTED, e.getTossMessage());
				}
				case PROCESSING -> throw new BusinessException(ErrorCode.PAYMENT_PENDING);
				case SERVER_ERROR -> {
					log.error("토스 승인 실패 (우리 서버 문제): orderId={}, code={}, message={}", payment.getOrderId(),
							e.getCode(), e.getTossMessage());
					throw new BusinessException(ErrorCode.PAYMENT_FAILED);
				}
				case UNKNOWN_RESULT -> {
					log.warn("토스 승인 결과를 몰라 조회함: orderId={}, paymentKey={}, code={}", payment.getOrderId(), paymentKey,
							e.getCode(), e);
					yield find(payment, paymentKey);
				}
			};
		}
	}

	// 조회도 실패하면 돈이 나갔는지 알 수 없다. 실패라고 답하지 않고 202를 준다.
	private TossPayment find(Payment payment, String paymentKey) {
		try {
			return tossPaymentClient.find(paymentKey);
		}
		catch (TossPaymentException e) {
			log.error("토스 조회 실패, 결제 결과를 모름: orderId={}, paymentKey={}, code={}", payment.getOrderId(), paymentKey,
					e.getCode(), e);
			throw new BusinessException(ErrorCode.PAYMENT_PENDING);
		}
	}

	// 아직 되돌리기를 만들지 않은 실패다. 돈이 나갔을 수 있어 로그에 남기고 500을 준다.
	// "결제 승인: 실패했을 때 되돌리기"에서 토스 취소로 바꾼다.
	private BusinessException unfinished(String what, Payment payment, String paymentKey, Throwable cause) {
		log.error("결제 승인 {}: 보상 필요. orderId={}, paymentKey={}", what, payment.getOrderId(), paymentKey, cause);
		return new BusinessException(ErrorCode.PAYMENT_FAILED);
	}

	// 결제를 다시 읽어 승인됐으면 그 응답을, 아니면 otherwise의 예외를 던진다.
	private ConfirmPaymentResponse approvedResponse(String orderId, Supplier<BusinessException> otherwise) {
		return paymentRepository.findByOrderId(orderId)
			.filter(p -> p.getStatus() == PaymentStatus.APPROVED)
			.map(this::toResponse)
			.orElseThrow(otherwise);
	}

	// 토스가 준 승인 시각을 서버 시간대로 바꾼다. 다른 시각 칸도 서버 시간대로 저장한다.
	private static LocalDateTime approvedAt(TossPayment toss) {
		if (toss.approvedAt() == null) {
			return LocalDateTime.now();
		}
		return toss.approvedAt().atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
	}

	private ConfirmPaymentResponse toResponse(Payment payment) {
		List<Long> scheduleSeatIds = reservationRepository.findAllByPaymentId(payment.getId())
			.stream()
			.map(Reservation::getScheduleSeatId)
			.toList();
		List<ConfirmPaymentResponse.Seat> seats = scheduleSeatRepository.findAllWithGradeByIds(scheduleSeatIds)
			.stream()
			.map(ss -> toSeat(ss.getSeat()))
			.sorted(Comparator.comparing(ConfirmPaymentResponse.Seat::seatId))
			.toList();
		return new ConfirmPaymentResponse(payment.getOrderId(), payment.getAmount(), seats);
	}

	private static ConfirmPaymentResponse.Seat toSeat(Seat seat) {
		return new ConfirmPaymentResponse.Seat(seat.getId(), seat.getSection(), seat.getRowLabel(), seat.getSeatNo(),
				seat.getSeatGrade().getName());
	}

}
