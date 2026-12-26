package com.linkstage.reservation.dto;

import java.time.LocalDateTime;

// 예매 목록 쿼리가 주는 한 줄. 예매한 좌석 하나다. 같은 결제의 좌석은 좌석 칸만 다르고 나머지가 모두 같다.
public record ReservationSeatRow(String orderId, int amount, LocalDateTime confirmedAt, String showTitle,
		String venueName, LocalDateTime startsAt, Long seatId, String section, String rowLabel, int seatNo,
		String grade) {
}
