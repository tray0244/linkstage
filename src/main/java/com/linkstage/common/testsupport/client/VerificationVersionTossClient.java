package com.linkstage.common.testsupport.client;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import com.linkstage.payment.client.TossErrorType;
import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentClient;
import com.linkstage.payment.client.TossPaymentException;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

// 가짜 토스(Verification Version). k6로 잴 때만 진짜 토스 대신 쓴다. 토스를 부르지 않고 늘 승인됐다고 답한다.
// 돈을 내지 않고 예매가 되는 기능이라 local 프로필에서 설정을 켰을 때만 Bean이 생긴다.
// 승인한 결제는 메모리에만 있다. 재고 나면 회차를 초기화한다. 남겨 두면 대사 배치가 토스에서 찾지 못해 5분마다 다시 본다.
@Slf4j
@Component
@Primary
@Profile("local")
@ConditionalOnProperty(name = "toss.verification-version", havingValue = "true")
public class VerificationVersionTossClient extends TossPaymentClient {

	// 주문 번호 → 승인한 결제
	private final Map<String, TossPayment> payments = new ConcurrentHashMap<>();

	public VerificationVersionTossClient() {
		super(null, null);
	}

	@PostConstruct
	void warn() {
		log.warn("가짜 토스(Verification Version)가 켜져 있다. 결제하지 않아도 예매된다. k6로 잴 때만 쓴다.");
	}

	// 같은 주문을 다시 승인하면 취소하기 전까지 토스처럼 처음 결과를 준다.
	@Override
	public TossPayment confirm(String paymentKey, String orderId, int amount) {
		return payments.computeIfAbsent(orderId,
				id -> new TossPayment(paymentKey, id, "DONE", amount, amount, OffsetDateTime.now()));
	}

	@Override
	public TossPayment find(String paymentKey) {
		return payments.values()
			.stream()
			.filter(payment -> payment.paymentKey().equals(paymentKey))
			.findFirst()
			.orElseThrow(() -> new TossPaymentException(TossErrorType.SERVER_ERROR, "NOT_FOUND_PAYMENT",
					"가짜 토스에 없는 결제입니다.", null));
	}

	@Override
	public Optional<TossPayment> findByOrderId(String orderId) {
		return Optional.ofNullable(payments.get(orderId));
	}

	@Override
	public void cancel(String paymentKey, String cancelReason) {
		TossPayment payment = find(paymentKey);
		payments.put(payment.orderId(), new TossPayment(paymentKey, payment.orderId(), "CANCELED", payment.totalAmount(),
				0, payment.approvedAt()));
	}

}
