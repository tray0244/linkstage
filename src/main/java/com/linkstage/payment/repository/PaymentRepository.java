package com.linkstage.payment.repository;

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

}
