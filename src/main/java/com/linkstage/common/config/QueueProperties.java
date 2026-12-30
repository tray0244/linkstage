package com.linkstage.common.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

// application.yml의 app.queue 설정.
// enabled: 대기열 스위치 (앱 전체)
// capacityPercent: 정원을 회차 전체 좌석 수의 몇 퍼센트로 할지
// minCapacity, maxCapacity: 정원의 가장 작은 값과 가장 큰 값
// admissionTtl: 입장 유지 시간. 이 시간이 지나면 입장 명단에서 빠진다
@ConfigurationProperties("app.queue")
public record QueueProperties(@DefaultValue("true") boolean enabled, @DefaultValue("10") int capacityPercent,
		@DefaultValue("150") int minCapacity, @DefaultValue("750") int maxCapacity,
		@DefaultValue("5m") Duration admissionTtl) {
}
