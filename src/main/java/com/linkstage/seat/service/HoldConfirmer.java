package com.linkstage.seat.service;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.linkstage.seat.entity.HoldGroupStatus;
import com.linkstage.seat.entity.SeatHoldStatus;
import com.linkstage.seat.repository.HoldGroupRepository;

import lombok.RequiredArgsConstructor;

// 결제 승인의 DB 확정에서 선점을 CONFIRMED로 바꾼다. 결제 패키지의 확정 트랜잭션이 부른다.
// 결제·예매 기록과 한 트랜잭션이어야 해서, 트랜잭션 없이 부르면 실패하게 했다 (MANDATORY).
@Component
@RequiredArgsConstructor
public class HoldConfirmer {

	private final HoldGroupRepository holdGroupRepository;

	// HOLDING일 때만 바꾸고, 바꿨으면 true다. 이 UPDATE가 hold_group 행을 잠근다 (잠그는 순서의 처음).
	// false면 그 사이에 다른 요청이 상태를 먼저 바꿨다. 같은 승인이 먼저 확정했거나, 좌석 풀기·만료가 먼저 끝났다.
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean confirm(Long holdGroupId) {
		if (holdGroupRepository.updateStatusIfHolding(holdGroupId, HoldGroupStatus.CONFIRMED) == 0) {
			return false;
		}
		holdGroupRepository.updateSeatStatusIfHeld(holdGroupId, SeatHoldStatus.CONFIRMED);
		return true;
	}

}
