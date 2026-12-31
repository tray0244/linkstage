package com.linkstage.show;

import java.time.LocalDateTime;

import org.springframework.jdbc.core.JdbcTemplate;

// 테스트 도우미: 시드 회차의 예매를 끝내고, 다시 연다. 회차 상태(ON_SALE)는 바꾸지 않는다.
// 끝낸 테스트는 다른 테스트가 같은 회차를 쓰므로 꼭 다시 연다.
public final class SalesCloseTestHelper {

	private SalesCloseTestHelper() {
	}

	public static void close(JdbcTemplate jdbc, long scheduleId) {
		setCloseAt(jdbc, scheduleId, LocalDateTime.now().minusSeconds(1));
	}

	// 시드와 같은 값(공연 전날 17시)으로 되돌린다. 시드의 공연은 19시에 시작한다.
	public static void reopen(JdbcTemplate jdbc, long scheduleId) {
		LocalDateTime startsAt = jdbc.queryForObject("SELECT starts_at FROM schedule WHERE id = ?", LocalDateTime.class,
				scheduleId);
		setCloseAt(jdbc, scheduleId, startsAt.minusDays(1).withHour(17));
	}

	private static void setCloseAt(JdbcTemplate jdbc, long scheduleId, LocalDateTime closeAt) {
		int updated = jdbc.update("UPDATE schedule SET sales_close_at = ? WHERE id = ? AND status = 'ON_SALE'", closeAt,
				scheduleId);
		if (updated != 1) {
			throw new IllegalStateException("판매 중인 회차가 없습니다: " + scheduleId);
		}
	}

}
