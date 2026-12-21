package com.linkstage.reservation.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.linkstage.reservation.entity.Reservation;

public interface ReservationRepository extends JpaRepository<Reservation, Long> {

	List<Reservation> findAllByPaymentId(Long paymentId);

}
