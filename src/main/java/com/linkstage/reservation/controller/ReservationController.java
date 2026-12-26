package com.linkstage.reservation.controller;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.linkstage.common.auth.LoginMember;
import com.linkstage.reservation.dto.MyReservationResponse;
import com.linkstage.reservation.service.ReservationQueryService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

@Tag(name = "예매", description = "확정된 내 예매. X-Member-Id 헤더가 필요하다")
@RestController
@RequiredArgsConstructor
public class ReservationController {

	private final ReservationQueryService reservationQueryService;

	@Operation(summary = "내 예매 목록", description = "확정된 내 예매를 결제마다 한 건으로 묶어 최근에 예매한 것부터 모두 준다. 성공하면 200, 예매가 없으면 빈 목록과 200, 회원 번호가 없으면 401 UNAUTHORIZED.")
	@GetMapping("/api/reservations/me")
	public List<MyReservationResponse> myReservations(@LoginMember Long memberId) {
		return reservationQueryService.findMyReservations(memberId);
	}

}
