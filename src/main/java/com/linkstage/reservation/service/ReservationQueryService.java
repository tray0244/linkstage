package com.linkstage.reservation.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.linkstage.reservation.dto.MyReservationResponse;
import com.linkstage.reservation.dto.ReservationSeatRow;
import com.linkstage.reservation.repository.ReservationRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReservationQueryService {

	private final ReservationRepository reservationRepository;

	// 확정된 내 예매를 결제마다 한 건으로 묶는다. LinkedHashMap이라 쿼리가 정한 순서가 그대로 남는다.
	public List<MyReservationResponse> findMyReservations(Long memberId) {
		Map<String, List<ReservationSeatRow>> rowsByOrderId = reservationRepository.findConfirmedSeats(memberId)
			.stream()
			.collect(Collectors.groupingBy(ReservationSeatRow::orderId, LinkedHashMap::new, Collectors.toList()));
		return rowsByOrderId.values().stream().map(MyReservationResponse::from).toList();
	}

}
