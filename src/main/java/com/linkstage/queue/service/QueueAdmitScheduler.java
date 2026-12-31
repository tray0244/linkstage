package com.linkstage.queue.service;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.linkstage.common.config.QueueProperties;
import com.linkstage.queue.repository.QueueLimitStore;
import com.linkstage.queue.repository.QueueStore;
import com.linkstage.show.entity.Schedule;
import com.linkstage.show.entity.ScheduleStatus;
import com.linkstage.show.repository.ScheduleRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// 1초마다 판매 중인 회차의 대기열을 배출한다. 예매가 끝난 회차는 줄을 지운다. 서버가 1대라 배출 리더 락은 두지 않는다 (설계.md 0절).
@Slf4j
@Component
@RequiredArgsConstructor
public class QueueAdmitScheduler {

	private final QueueProperties queueProperties;

	private final ScheduleRepository scheduleRepository;

	private final QueueStore queueStore;

	private final QueueLimitStore queueLimitStore;

	@Scheduled(fixedDelay = 1000)
	public void admitAll() {
		if (!queueProperties.enabled()) {
			return;
		}
		long now = System.currentTimeMillis();
		long expireAt = now + queueProperties.admissionTtl().toMillis();
		LocalDateTime nowDateTime = LocalDateTime.now();
		for (Schedule schedule : targetSchedules()) {
			Long scheduleId = schedule.getId();
			// 한 회차에서 실패해도 다른 회차의 배출은 계속한다.
			try {
				// 매번 지운다. 종료 시각 직전에 확인을 통과한 사람이 줄을 지운 뒤에 들어올 수 있다.
				if (schedule.isSalesClosed(nowDateTime)) {
					queueStore.clearQueue(scheduleId);
					continue;
				}
				int capacity = queueLimitStore.capacity(scheduleId);
				// 하드캡(한 번에 들이는 최대 인원)은 정원과 같게 두어 빈자리를 한 번에 채운다.
				// 좌석 현황이나 좌석 잡기가 느려지면 정원보다 작은 수로 바꾼다.
				queueStore.admit(scheduleId, now, capacity, capacity, expireAt);
			}
			catch (RuntimeException e) {
				log.error("대기열 배출 실패: 회차 {}", scheduleId, e);
			}
		}
	}

	// 배출하거나 줄을 지울 회차 목록을 가져오는 유일한 곳. 지금은 DB에서 판매 중(ON_SALE)인 회차를 매번 읽는다.
	// 나중에 Redis Set으로 바꾸면 이 메서드만 고친다.
	List<Schedule> targetSchedules() {
		return scheduleRepository.findAllByStatus(ScheduleStatus.ON_SALE);
	}

}
