package com.linkstage.queue.repository;

import org.springframework.stereotype.Component;

import com.linkstage.common.config.QueueProperties;
import com.linkstage.show.repository.ScheduleSeatRepository;

import lombok.RequiredArgsConstructor;

// 회차의 정원을 정하는 유일한 곳이다.
@Component
@RequiredArgsConstructor
public class QueueLimitStore {

	private final QueueProperties queueProperties;

	private final ScheduleSeatRepository scheduleSeatRepository;

	// 회차 전체 좌석 수의 정한 퍼센트. 팔린 좌석도 세고 소수점은 버린다. 최소보다 작으면 최소, 최대보다 크면 최대로 한다.
	// 좌석 수를 기억해 두지 않고 매번 센다. 좌석을 넣기 전에 센 값이 남으면 정원이 계속 틀린다. 10,000석을 세는 데 7ms쯤 걸린다.
	public int capacity(long scheduleId) {
		long seats = scheduleSeatRepository.countByScheduleId(scheduleId);
		return Math.clamp(seats * queueProperties.capacityPercent() / 100, queueProperties.minCapacity(),
				queueProperties.maxCapacity());
	}

}
