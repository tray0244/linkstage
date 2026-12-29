package com.linkstage.batch.service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.linkstage.payment.entity.Payment;
import com.linkstage.payment.entity.ReconcileResult;
import com.linkstage.payment.repository.PaymentRepository;
import com.linkstage.payment.service.PaymentReconciler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// 대사 배치. 5분마다 우리 결제를 토스와 비교한다. 결제 하나를 처리하는 일은 PaymentReconciler가 한다.
// 앱을 켜면 바로 한 번 돌고, 한 번이 끝나고 5분 뒤에 다시 돈다.
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentReconcileScheduler {

	// 좌석을 잡은 지 15분(선점 10분 + 5분)이 지난 결제부터 본다. 그때는 진행 중인 승인이 없어서, 곧 성공할 결제를 환불하지 않는다.
	// 선점 시간이나 토스 시간 제한(TossClientConfig)을 늘리면 다시 본다.
	private static final Duration AFTER_EXPIRED = Duration.ofMinutes(5);

	// 토스 테스트 환경은 API마다 1분에 100번까지 받는다.
	private static final int MAX_PER_RUN = 100;

	private final PaymentRepository paymentRepository;

	private final PaymentReconciler paymentReconciler;

	@Scheduled(fixedDelay = 5, timeUnit = TimeUnit.MINUTES)
	public void reconcileAll() {
		List<Payment> targets = paymentRepository.findReconcileTargets(LocalDateTime.now().minus(AFTER_EXPIRED),
				Limit.of(MAX_PER_RUN));
		if (targets.isEmpty()) {
			return;
		}
		List<ReconcileResult> results = targets.stream().map(this::reconcile).flatMap(Optional::stream).toList();
		log.info("대사 {}건: 맞음 {}, 환불함 {}, 예매가 남음 {}, 다음에 다시 {}", targets.size(),
				Collections.frequency(results, ReconcileResult.MATCHED),
				Collections.frequency(results, ReconcileResult.REFUNDED),
				Collections.frequency(results, ReconcileResult.RESERVATION_REMAINS), targets.size() - results.size());
	}

	// 결제 하나가 실패해도 나머지를 계속 본다.
	private Optional<ReconcileResult> reconcile(Payment payment) {
		try {
			return paymentReconciler.reconcile(payment);
		}
		catch (RuntimeException e) {
			log.error("대사 실패, 다음 배치가 다시 봄: orderId={}", payment.getOrderId(), e);
			return Optional.empty();
		}
	}

}
