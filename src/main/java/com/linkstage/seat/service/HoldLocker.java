package com.linkstage.seat.service;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.common.exception.ErrorMessage;
import com.linkstage.seat.entity.HoldGroupStatus;
import com.linkstage.seat.repository.HoldGroupRepository;

import lombok.RequiredArgsConstructor;

// 다른 패키지의 트랜잭션 안에서 선점 행을 잠그고 HOLDING인지 본다. 결제 준비의 저장이 부른다.
// 잠금은 부른 쪽 트랜잭션이 끝날 때 풀린다. 그래서 트랜잭션 없이 부르면 실패하게 했다 (MANDATORY).
@Component
@RequiredArgsConstructor
public class HoldLocker {

	private final HoldGroupRepository holdGroupRepository;

	@Transactional(propagation = Propagation.MANDATORY)
	public void lockHolding(Long holdGroupId) {
		HoldGroupStatus status = holdGroupRepository.findByIdForUpdate(holdGroupId)
			.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.HOLD_NOT_FOUND))
			.getStatus();
		throwIfNotHolding(status);
	}

	public static void throwIfNotHolding(HoldGroupStatus status) {
		switch (status) {
			case CONFIRMED -> throw new BusinessException(ErrorCode.ALREADY_PAID);
			case RELEASED -> throw new BusinessException(ErrorCode.HOLD_EXPIRED, ErrorMessage.HOLD_RELEASED);
			case EXPIRED -> throw new BusinessException(ErrorCode.HOLD_EXPIRED);
			case HOLDING -> {
			}
		}
	}

}
