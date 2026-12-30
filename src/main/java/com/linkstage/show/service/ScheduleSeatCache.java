package com.linkstage.show.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.linkstage.common.config.SeatListProperties;
import com.linkstage.show.dto.ScheduleSeatsResponse;

// 한 번 읽은 회차 좌석 현황을 정한 시간 동안 앱 메모리에 두고 함께 쓴다.
// 예매가 열리면 정원만큼의 사람이 한꺼번에 좌석 현황을 연다. 사람마다 모든 좌석을 DB에서 읽으면 DB 연결이 모자라 밀린다.
// 좌석 상태가 그 시간만큼 늦게 보일 수 있다. 좌석 잡기는 이 결과를 쓰지 않으므로 두 번 팔리지 않는다.
@Component
public class ScheduleSeatCache {

	private final ScheduleSeatQueryService scheduleSeatQueryService;

	private final Cache<Long, ScheduleSeatsResponse> cache;

	@Autowired
	public ScheduleSeatCache(ScheduleSeatQueryService scheduleSeatQueryService, SeatListProperties properties) {
		this(scheduleSeatQueryService, properties, Ticker.systemTicker());
	}

	ScheduleSeatCache(ScheduleSeatQueryService scheduleSeatQueryService, SeatListProperties properties,
			Ticker ticker) {
		this.scheduleSeatQueryService = scheduleSeatQueryService;
		this.cache = Caffeine.newBuilder().expireAfterWrite(properties.cacheTtl()).ticker(ticker).build();
	}

	// 결과가 없을 때 같은 회차를 여러 명이 함께 부르면 한 번만 읽고, 나머지는 기다렸다가 같은 결과를 받는다.
	// 없는 회차는 예외가 나서 아무것도 남지 않는다.
	public ScheduleSeatsResponse findSeats(Long scheduleId) {
		return cache.get(scheduleId, scheduleSeatQueryService::findSeats);
	}

}
