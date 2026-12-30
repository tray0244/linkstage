package com.linkstage.common.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

// application.yml의 app.seat-list 설정.
// cacheTtl: 한 번 읽은 좌석 현황을 함께 쓰는 시간. 0이면 매번 새로 읽는다
@ConfigurationProperties("app.seat-list")
public record SeatListProperties(@DefaultValue("1s") Duration cacheTtl) {
}
