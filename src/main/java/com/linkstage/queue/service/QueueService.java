package com.linkstage.queue.service;

import java.util.Optional;

import org.springframework.stereotype.Service;

import com.linkstage.common.config.QueueProperties;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.common.exception.ErrorMessage;
import com.linkstage.queue.dto.QueueResponse;
import com.linkstage.queue.repository.QueueStore;
import com.linkstage.show.entity.Schedule;
import com.linkstage.show.repository.ScheduleRepository;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class QueueService {

	private final QueueProperties queueProperties;

	private final ScheduleRepository scheduleRepository;

	private final QueueStore queueStore;

	// 대기열 스위치와 관계없이 회차를 먼저 검사한다. 회차 조회는 한 번으로 있는지와 판매 중인지를 함께 본다.
	public QueueResponse join(Long memberId, Long scheduleId) {
		Schedule schedule = scheduleRepository.findById(scheduleId)
			.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.SCHEDULE_NOT_FOUND + scheduleId));
		if (!schedule.isOnSale()) {
			throw new BusinessException(ErrorCode.NOT_ON_SALE, ErrorMessage.SCHEDULE_NOT_ON_SALE + scheduleId);
		}
		if (!queueProperties.enabled()) {
			return QueueResponse.admitted();
		}
		long now = System.currentTimeMillis();
		Optional<Long> position = queueStore.join(scheduleId, memberId, now);
		if (position.isPresent()) {
			return QueueResponse.waiting(position.get());
		}
		// 줄 선 직후 순번이 없다 = 그 사이에 배출이 끼어 이미 입장했다. 입장 명단에서 확인한다.
		if (queueStore.isAdmitted(scheduleId, memberId, now)) {
			return QueueResponse.admitted();
		}
		// 줄에도 명단에도 없다. 지금 구조에서는 생길 수 없는 경우라 예외로 남긴다.
		throw new IllegalStateException("줄 선 직후 순번도 입장 기록도 없습니다: 회차 " + scheduleId + ", 회원 " + memberId);
	}

	// 폴링용이라 DB를 보지 않고 Redis만 본다. 입장 명단을 먼저 보고, 없으면 줄을 본다.
	public QueueResponse myPosition(Long memberId, Long scheduleId) {
		if (!queueProperties.enabled()) {
			throw new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.QUEUE_DISABLED);
		}
		if (queueStore.isAdmitted(scheduleId, memberId, System.currentTimeMillis())) {
			return QueueResponse.admitted();
		}
		Optional<Long> position = queueStore.position(scheduleId, memberId);
		if (position.isPresent()) {
			return QueueResponse.waiting(position.get());
		}
		// 명단을 본 뒤 줄을 보기 전에 배출이 끼면 그 사이에 입장한 것이다. 명단을 한 번 더 본다.
		if (queueStore.isAdmitted(scheduleId, memberId, System.currentTimeMillis())) {
			return QueueResponse.admitted();
		}
		throw new BusinessException(ErrorCode.NOT_FOUND, ErrorMessage.NOT_IN_QUEUE);
	}

	// 예매 페이지에서 나간 회원이나 예매를 끝낸 회원을 입장 명단에서 뺀다. 빈자리는 다음 배출이 채운다.
	// 잡아 둔 좌석은 풀지 않는다. 결제는 입장 명단을 보지 않으므로 계속할 수 있다.
	public void leave(Long memberId, Long scheduleId) {
		if (!queueProperties.enabled()) {
			return;
		}
		queueStore.leaveAdmission(scheduleId, memberId);
	}

}
