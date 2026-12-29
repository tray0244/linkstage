package com.linkstage.reservation.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.linkstage.reservation.dto.ReservationSeatRow;
import com.linkstage.reservation.entity.Reservation;
import com.linkstage.reservation.entity.ReservationStatus;

public interface ReservationRepository extends JpaRepository<Reservation, Long> {

	List<Reservation> findAllByPaymentId(Long paymentId);

	boolean existsByPaymentIdAndStatus(Long paymentId, ReservationStatus status);

	// 회원의 확정된 예매를 좌석마다 한 줄로, 공연과 좌석 정보까지 쿼리 1번으로 가져온다. 최근에 예매한 것부터 준다.
	@Query("select new com.linkstage.reservation.dto.ReservationSeatRow(p.orderId, p.amount, r.confirmedAt, sh.title,"
			+ " sh.venueName, sc.startsAt, s.id, s.section, s.rowLabel, s.seatNo, g.name)"
			+ " from Reservation r join Payment p on p.id = r.paymentId"
			+ " join ScheduleSeat ss on ss.id = r.scheduleSeatId join ss.schedule sc join sc.show sh"
			+ " join ss.seat s join s.seatGrade g"
			+ " where r.memberId = :memberId"
			+ " and r.status = com.linkstage.reservation.entity.ReservationStatus.CONFIRMED"
			+ " order by r.confirmedAt desc, p.id desc, s.id")
	List<ReservationSeatRow> findConfirmedSeats(@Param("memberId") Long memberId);

}
