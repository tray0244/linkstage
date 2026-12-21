package com.linkstage.reservation.entity;

import java.time.LocalDateTime;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

// 예매. 좌석 하나에 한 행이다. 다른 패키지의 엔티티는 id만 둔다.
// active_seat_uk는 DB가 status로 계산하는 칸이라 엔티티에 두지 않는다.
@Entity
@Table(name = "reservation")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Reservation {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "member_id", nullable = false)
	private Long memberId;

	@Column(name = "schedule_seat_id", nullable = false)
	private Long scheduleSeatId;

	@Column(name = "hold_group_id", nullable = false)
	private Long holdGroupId;

	@Column(name = "payment_id", nullable = false)
	private Long paymentId;

	@Enumerated(EnumType.STRING)
	@JdbcTypeCode(SqlTypes.VARCHAR)
	@Column(nullable = false, length = 30)
	private ReservationStatus status;

	@Column(name = "confirmed_at", nullable = false)
	private LocalDateTime confirmedAt;

	@Column(name = "created_at", insertable = false, updatable = false)
	private LocalDateTime createdAt;

	@Column(name = "updated_at", insertable = false, updatable = false)
	private LocalDateTime updatedAt;

	public static Reservation confirmed(Long memberId, Long scheduleSeatId, Long holdGroupId, Long paymentId,
			LocalDateTime confirmedAt) {
		Reservation reservation = new Reservation();
		reservation.memberId = memberId;
		reservation.scheduleSeatId = scheduleSeatId;
		reservation.holdGroupId = holdGroupId;
		reservation.paymentId = paymentId;
		reservation.status = ReservationStatus.CONFIRMED;
		reservation.confirmedAt = confirmedAt;
		return reservation;
	}

}
