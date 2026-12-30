package com.linkstage.show.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.linkstage.common.config.SeatListProperties;
import com.linkstage.common.exception.BusinessException;
import com.linkstage.common.exception.ErrorCode;
import com.linkstage.show.dto.ScheduleSeatsResponse;
import com.linkstage.show.dto.ScheduleSeatsResponse.SeatResponse;
import com.linkstage.show.dto.SeatStatus;

// 결과를 두는 시간은 1초다. 실제로 기다리지 않고 시계를 직접 움직인다.
class ScheduleSeatCacheTest {

	final AtomicLong nanos = new AtomicLong();

	final ScheduleSeatQueryService queryService = mock(ScheduleSeatQueryService.class);

	final ScheduleSeatCache cache = new ScheduleSeatCache(queryService,
			new SeatListProperties(Duration.ofSeconds(1)), nanos::get);

	@Test
	void 일초가_지나기_전에는_같은_결과를_주고_지나면_바뀐_좌석을_준다() {
		given(queryService.findSeats(1L)).willReturn(seats(1L, SeatStatus.AVAILABLE), seats(1L, SeatStatus.HELD));

		assertThat(cache.findSeats(1L)).isEqualTo(seats(1L, SeatStatus.AVAILABLE));
		pass(Duration.ofMillis(999));
		assertThat(cache.findSeats(1L)).isEqualTo(seats(1L, SeatStatus.AVAILABLE));
		pass(Duration.ofMillis(1));
		assertThat(cache.findSeats(1L)).isEqualTo(seats(1L, SeatStatus.HELD));
	}

	@Test
	void 다른_회차의_결과와_섞이지_않는다() {
		given(queryService.findSeats(1L)).willReturn(seats(1L, SeatStatus.AVAILABLE));
		given(queryService.findSeats(2L)).willReturn(seats(2L, SeatStatus.HELD));

		assertThat(cache.findSeats(1L)).isEqualTo(seats(1L, SeatStatus.AVAILABLE));
		assertThat(cache.findSeats(2L)).isEqualTo(seats(2L, SeatStatus.HELD));
	}

	@Test
	void 없는_회차는_예외를_그대로_주고_아무것도_남기지_않는다() {
		given(queryService.findSeats(1L)).willThrow(new BusinessException(ErrorCode.NOT_FOUND, "없음"))
			.willReturn(seats(1L, SeatStatus.AVAILABLE));

		assertThatThrownBy(() -> cache.findSeats(1L)).isInstanceOf(BusinessException.class);
		assertThat(cache.findSeats(1L)).isEqualTo(seats(1L, SeatStatus.AVAILABLE));
		verify(queryService, times(2)).findSeats(1L);
	}

	void pass(Duration duration) {
		nanos.addAndGet(duration.toNanos());
	}

	static ScheduleSeatsResponse seats(Long scheduleId, SeatStatus status) {
		return new ScheduleSeatsResponse(scheduleId, List.of(new SeatResponse(1L, "A", "1", 1, "R", 110000, status)));
	}

}
