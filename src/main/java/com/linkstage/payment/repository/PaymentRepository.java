package com.linkstage.payment.repository;

import java.time.LocalDateTime;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.linkstage.payment.entity.Payment;

public interface PaymentRepository extends JpaRepository<Payment, Long> {

	// hold_group_id는 UNIQUE라 많아야 하나다.
	Optional<Payment> findByHoldGroupId(Long holdGroupId);

	// READY일 때만 닫는다. 승인 중이거나 끝난 결제를 덮어쓰지 않는다.
	@Modifying
	@Query("update Payment p set p.status = com.linkstage.payment.entity.PaymentStatus.CLOSED"
			+ " where p.holdGroupId = :holdGroupId and p.status = com.linkstage.payment.entity.PaymentStatus.READY")
	int closeIfReady(@Param("holdGroupId") Long holdGroupId);

	Optional<Payment> findByOrderId(String orderId);

	// READY일 때만 승인으로 바꾼다. 그 사이에 결제가 닫혔으면 0행이다.
	@Modifying
	@Query("update Payment p set p.status = com.linkstage.payment.entity.PaymentStatus.APPROVED,"
			+ " p.paymentKey = :paymentKey, p.approvedAt = :approvedAt"
			+ " where p.id = :id and p.status = com.linkstage.payment.entity.PaymentStatus.READY")
	int approveIfReady(@Param("id") Long id, @Param("paymentKey") String paymentKey,
			@Param("approvedAt") LocalDateTime approvedAt);

	// READY나 CLOSED일 때만 취소로 바꾼다. 이미 승인된 결제는 바꾸지 않는다 (0행).
	// CLOSED도 바꾸는 까닭: 토스 승인 사이에 좌석이 풀리면 결제가 먼저 닫힌다. 그래도 돈은 나갔으므로 취소로 남긴다.
	@Modifying
	@Query("update Payment p set p.status = com.linkstage.payment.entity.PaymentStatus.CANCELED,"
			+ " p.paymentKey = :paymentKey, p.failReason = :failReason"
			+ " where p.id = :id and p.status in (com.linkstage.payment.entity.PaymentStatus.READY,"
			+ " com.linkstage.payment.entity.PaymentStatus.CLOSED)")
	int cancelIfReadyOrClosed(@Param("id") Long id, @Param("paymentKey") String paymentKey,
			@Param("failReason") String failReason);

}
