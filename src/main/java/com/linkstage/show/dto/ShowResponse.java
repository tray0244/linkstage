package com.linkstage.show.dto;

import java.time.LocalDateTime;
import java.util.List;

import com.linkstage.show.entity.Schedule;
import com.linkstage.show.entity.ScheduleStatus;
import com.linkstage.show.entity.Show;

public record ShowResponse(Long id, String title, String venueName, LocalDateTime openAt, int maxTicketsPerOrder,
		List<ScheduleResponse> schedules) {

	public record ScheduleResponse(Long id, LocalDateTime startsAt, LocalDateTime salesCloseAt,
			ScheduleStatus status) {

		// 예매가 끝난 회차는 DB의 상태와 관계없이 FINISHED로 준다.
		public static ScheduleResponse from(Schedule schedule, LocalDateTime now) {
			ScheduleStatus status = schedule.isSalesClosed(now) ? ScheduleStatus.FINISHED : schedule.getStatus();
			return new ScheduleResponse(schedule.getId(), schedule.getStartsAt(), schedule.getSalesCloseAt(), status);
		}

	}

	public static ShowResponse from(Show show, LocalDateTime now) {
		List<ScheduleResponse> schedules = show.getSchedules()
			.stream()
			.map(schedule -> ScheduleResponse.from(schedule, now))
			.toList();
		return new ShowResponse(show.getId(), show.getTitle(), show.getVenueName(), show.getOpenAt(),
				show.getMaxTicketsPerOrder(), schedules);
	}

}
