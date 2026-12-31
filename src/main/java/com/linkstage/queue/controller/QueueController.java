package com.linkstage.queue.controller;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.linkstage.common.auth.LoginMember;
import com.linkstage.queue.dto.QueueResponse;
import com.linkstage.queue.service.QueueService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

@Tag(name = "대기열", description = "회차별 대기열에 줄 서고, 내 순번을 확인하고, 예매 페이지에서 나간다. X-Member-Id 헤더가 필요하다")
@RestController
@RequiredArgsConstructor
public class QueueController {

	private final QueueService queueService;

	@Operation(summary = "대기열 줄 서기", description = "줄 서고 내 순번을 준다. 이미 줄 서 있거나 입장한 회원이 다시 줄 서면 입장 명단에서 빠지고 줄 맨 뒤로 간다. 성공하면 200, 없는 회차는 404 NOT_FOUND, 판매 중이 아닌 회차는 409 NOT_ON_SALE, 예매가 끝난 회차는 409 SALES_CLOSED. 대기열이 꺼져 있으면 같은 검사 뒤 바로 ADMITTED.")
	@PostMapping("/api/schedules/{scheduleId}/queue")
	public QueueResponse join(@PathVariable Long scheduleId, @LoginMember Long memberId) {
		return queueService.join(memberId, scheduleId);
	}

	@Operation(summary = "내 순번 확인", description = "몇 초마다 불러서 내 상태를 확인한다. 입장했으면 200 ADMITTED, 줄에 있으면 200 WAITING과 순번(맨 앞이 1). 입장 명단과 줄에 모두 없거나 대기열이 꺼져 있으면 404 NOT_FOUND. 예매가 끝나면 줄이 지워지고 409 SALES_CLOSED.")
	@GetMapping("/api/schedules/{scheduleId}/queue/me")
	public QueueResponse myPosition(@PathVariable Long scheduleId, @LoginMember Long memberId) {
		return queueService.myPosition(memberId, scheduleId);
	}

	@Operation(summary = "예매 페이지 나가기", description = "예매 페이지에 들어온 회원을 입장 명단에서 뺀다. 빈자리에는 대기줄 맨 앞사람이 들어온다. 잡아 둔 좌석은 풀지 않는다. 대기줄에서 기다리는 회원이 부르면 순번은 그대로다. 입장하지 않았어도 204, 회원 번호가 없으면 401 UNAUTHORIZED.")
	@DeleteMapping("/api/schedules/{scheduleId}/admission/me")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void leave(@PathVariable Long scheduleId, @LoginMember Long memberId) {
		queueService.leave(memberId, scheduleId);
	}

}
