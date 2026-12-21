package com.linkstage.payment.dto;

import java.util.List;

// orderId가 예매 번호다. 좌석 칸 이름은 회차 좌석 현황 API와 같다.
public record ConfirmPaymentResponse(String orderId, int amount, List<Seat> seats) {

	public record Seat(Long seatId, String section, String rowLabel, int seatNo, String grade) {
	}

}
