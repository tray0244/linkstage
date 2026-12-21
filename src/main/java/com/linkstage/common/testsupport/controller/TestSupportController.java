package com.linkstage.common.testsupport.controller;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.linkstage.common.testsupport.service.CheckoutPageService;
import com.linkstage.common.testsupport.service.TestSupportService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

// 테스트 전용 API. local 프로필에서만 켜진다. 다른 프로필에서는 이 주소가 404다.
@Tag(name = "테스트 전용", description = "local 프로필에서만 켜지는 API")
@RestController
@Profile("local")
@RequiredArgsConstructor
public class TestSupportController {

	private final TestSupportService testSupportService;

	private final CheckoutPageService checkoutPageService;

	@Operation(summary = "회차 좌석 초기화", description = "k6를 다시 돌리기 전에 회차의 예매·결제·선점 기록과 Redis 좌석·대기열 키를 지우고 좌석을 AVAILABLE로 되돌린다. 성공하면 204, 없는 회차는 404 NOT_FOUND.")
	@PostMapping("/api/test/schedules/{scheduleId}/reset")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void resetSchedule(@PathVariable Long scheduleId) {
		testSupportService.resetSchedule(scheduleId);
	}

	@Operation(summary = "결제창 페이지", description = "결제 승인을 토스 샌드박스로 손으로 시험하는 임시 HTML. 결제 준비 → 토스 결제창 → 결제 승인 확인을 차례로 부른다. 성공하면 200.")
	@GetMapping(value = "/test/checkout", produces = MediaType.TEXT_HTML_VALUE)
	public String checkoutPage() {
		return checkoutPageService.page();
	}

}
