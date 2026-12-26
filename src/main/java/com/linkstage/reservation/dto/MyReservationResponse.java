package com.linkstage.reservation.dto;

import java.time.LocalDateTime;
import java.util.List;

// 내 예매 한 건. 한 번에 결제한 좌석을 묶는다. orderId가 예매 번호다. 좌석 칸 이름은 결제 승인 응답과 같다.
public record MyReservationResponse(String orderId, String showTitle, String venueName, LocalDateTime startsAt,
		int amount, LocalDateTime confirmedAt, List<ReservedSeat> seats) {

	public record ReservedSeat(Long seatId, String section, String rowLabel, int seatNo, String grade) {
	}

	// rows는 한 결제의 좌석들이다. 좌석 말고는 모두 같은 값이라 첫 줄에서 읽는다.
	public static MyReservationResponse from(List<ReservationSeatRow> rows) {
		ReservationSeatRow first = rows.getFirst();
		List<ReservedSeat> seats = rows.stream()
			.map(row -> new ReservedSeat(row.seatId(), row.section(), row.rowLabel(), row.seatNo(), row.grade()))
			.toList();
		return new MyReservationResponse(first.orderId(), first.showTitle(), first.venueName(), first.startsAt(),
				first.amount(), first.confirmedAt(), seats);
	}

}
