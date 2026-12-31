package com.linkstage.queue.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.common.config.QueueProperties;
import com.linkstage.common.config.SchedulingConfig;
import com.linkstage.queue.repository.AdmissionTestHelper;
import com.linkstage.queue.repository.QueueStore;
import com.linkstage.show.SalesCloseTestHelper;

// 시드의 1·2번 회차(둘 다 판매 중)로 확인한다. 테스트에서는 스케줄러가 스스로 돌지 않으므로 admitAll()을 직접 부른다.
// 시드 회차는 50석이라 정원이 최소인 150명이다 (application.yml).
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class QueueAdmitSchedulerTest {

	static final int SEED_CAPACITY = 150;

	// 정원이 서로 다른 두 회차를 만들 때 쓰는 번호. 시드와 겹치지 않는다.
	static final long SHOW_ID = 900L;

	static final long LARGE_SCHEDULE_ID = 901L;

	static final long SMALL_SCHEDULE_ID = 902L;

	@Autowired
	QueueAdmitScheduler scheduler;

	@Autowired
	QueueService queueService;

	@Autowired
	QueueProperties queueProperties;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	ApplicationContext context;

	// 실제 QueueStore를 감싸서, 정한 회차에서만 예외를 던지게 한다.
	@MockitoSpyBean
	QueueStore queueStore;

	@AfterEach
	void cleanUp() {
		for (long scheduleId : List.of(1L, 2L, LARGE_SCHEDULE_ID, SMALL_SCHEDULE_ID)) {
			redis.delete(List.of(QueueStore.key(scheduleId), QueueStore.activeKey(scheduleId)));
		}
		// 회차 상태나 예매 종료 시각을 바꾼 테스트가 있으므로 되돌린다.
		jdbc.update("UPDATE schedule SET status = 'ON_SALE' WHERE id IN (1, 2)");
		SalesCloseTestHelper.reopen(jdbc, 1);
		SalesCloseTestHelper.reopen(jdbc, 2);
		// 공연을 지우면 회차, 좌석, 회차 좌석도 함께 지워진다.
		jdbc.update("DELETE FROM `show` WHERE id = ?", SHOW_ID);
	}

	@Test
	void 테스트에서는_스케줄러가_스스로_돌지_않는다() {
		assertThat(context.getBeanNamesForType(SchedulingConfig.class)).isEmpty();
	}

	@Test
	void 명단이_비어_있고_줄이_정원보다_길면_배출_한_번에_정원만큼_입장한다() {
		lineUp(1L, SEED_CAPACITY + 30);
		assertThat(activeSize(1L)).isZero();

		scheduler.admitAll();

		assertThat(activeSize(1L)).isEqualTo(SEED_CAPACITY);
		assertThat(queueSize(1L)).isEqualTo(30);
	}

	// 좌석 7,500석이 넘는 회차를 만들지 않고 설정 값만 본다. 계산은 QueueLimitStoreTest가 확인한다.
	@Test
	void 설정의_가장_큰_정원은_750명이다() {
		assertThat(queueProperties.maxCapacity()).isEqualTo(750);
	}

	@Test
	void 회차마다_자기_좌석_수의_10퍼센트만큼_한_번에_입장한다() {
		createTwoSchedules(3000, 2000);
		// 팔린 좌석도 정원을 정할 때 센다.
		assertThat(jdbc.update("UPDATE schedule_seat SET status = 'RESERVED' WHERE schedule_id = ? LIMIT 1000",
				LARGE_SCHEDULE_ID)).isEqualTo(1000);
		lineUp(LARGE_SCHEDULE_ID, 400);
		lineUp(SMALL_SCHEDULE_ID, 400);

		scheduler.admitAll();

		assertThat(activeSize(LARGE_SCHEDULE_ID)).isEqualTo(300);
		assertThat(activeSize(SMALL_SCHEDULE_ID)).isEqualTo(200);
		assertThat(queueSize(LARGE_SCHEDULE_ID)).isEqualTo(100);
		assertThat(queueSize(SMALL_SCHEDULE_ID)).isEqualTo(200);
	}

	@Test
	void 예매_페이지에서_두_명이_나가면_다음_배출에서_줄_맨_앞의_두_명이_들어온다() {
		lineUp(1L, SEED_CAPACITY + 3);
		scheduler.admitAll();
		scheduler.admitAll();
		// 자리가 없으면 더 들어오지 않는다.
		assertThat(activeSize(1L)).isEqualTo(SEED_CAPACITY);

		queueService.leave(1L, 1L);
		queueService.leave(2L, 1L);
		scheduler.admitAll();

		assertThat(activeSize(1L)).isEqualTo(SEED_CAPACITY);
		assertThat(queueStore.isAdmitted(1L, SEED_CAPACITY + 1, System.currentTimeMillis())).isTrue();
		assertThat(queueStore.isAdmitted(1L, SEED_CAPACITY + 2, System.currentTimeMillis())).isTrue();
		assertThat(queueStore.position(1L, SEED_CAPACITY + 3)).contains(1L);
	}

	@Test
	void 판매_중이_아닌_회차는_배출하지_않는다() {
		jdbc.update("UPDATE schedule SET status = 'READY' WHERE id = 2");
		lineUp(2L, 30);

		scheduler.admitAll();

		assertThat(activeSize(2L)).isZero();
		assertThat(queueSize(2L)).isEqualTo(30);
	}

	@Test
	void 예매가_끝난_회차는_줄만_지우고_아무도_들이지_않는다() {
		lineUp(1L, 30);
		lineUp(2L, SEED_CAPACITY + 30);
		AdmissionTestHelper.admit(redis, 1L, 901, 902);
		SalesCloseTestHelper.close(jdbc, 1);

		scheduler.admitAll();

		assertThat(queueSize(1L)).isZero();
		// 끝나기 전에 입장한 두 명은 명단에 그대로 있다. 줄에 있던 사람은 들어오지 않았다.
		assertThat(activeSize(1L)).isEqualTo(2);
		// 끝나지 않은 회차는 지금처럼 배출하고 줄이 남는다.
		assertThat(activeSize(2L)).isEqualTo(SEED_CAPACITY);
		assertThat(queueSize(2L)).isEqualTo(30);
	}

	@Test
	void 줄을_지우다_실패해도_다음_회차는_배출한다() {
		doThrow(new IllegalStateException("줄 지우기 실패 흉내")).when(queueStore).clearQueue(1L);
		lineUp(2L, 30);
		SalesCloseTestHelper.close(jdbc, 1);

		scheduler.admitAll();

		verify(queueStore).clearQueue(1L);
		assertThat(activeSize(2L)).isEqualTo(30);
	}

	@Test
	void 한_회차에서_실패해도_다음_회차는_배출한다() {
		doThrow(new IllegalStateException("배출 실패 흉내")).when(queueStore)
			.admit(eq(1L), anyLong(), anyInt(), anyInt(), anyLong());
		lineUp(1L, 30);
		lineUp(2L, 30);

		scheduler.admitAll();

		assertThat(activeSize(1L)).isZero();
		assertThat(activeSize(2L)).isEqualTo(30);
	}

	// 판매 중인 회차 두 개를 만든다. 두 회차는 같은 공연의 좌석을 앞에서부터 쓴다.
	private void createTwoSchedules(int largeSeats, int smallSeats) {
		jdbc.update("INSERT INTO `show` (id, created_by_id, title, venue_name, open_at, status)"
				+ " VALUES (?, 1, '정원 테스트', '테스트홀', NOW(), 'ON_SALE')", SHOW_ID);
		jdbc.update("INSERT INTO seat_grade (id, show_id, name, price) VALUES (?, ?, 'R', 1000)", SHOW_ID, SHOW_ID);
		// 0~9를 네 번 곱해 번호 1~10,000을 만들고, 필요한 만큼만 넣는다.
		String digit = "(SELECT 0 n UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4"
				+ " UNION SELECT 5 UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9)";
		jdbc.update("INSERT INTO seat (show_id, seat_grade_id, section, row_label, seat_no)"
				+ " SELECT ?, ?, 'A', '1', a.n * 1000 + b.n * 100 + c.n * 10 + d.n + 1 AS no" + " FROM " + digit + " a, " + digit
				+ " b, " + digit + " c, " + digit + " d HAVING no <= ?", SHOW_ID, SHOW_ID, largeSeats);
		createSchedule(LARGE_SCHEDULE_ID, largeSeats);
		createSchedule(SMALL_SCHEDULE_ID, smallSeats);
	}

	private void createSchedule(long scheduleId, int seats) {
		LocalDateTime tomorrow = LocalDateTime.now().plusDays(1);
		jdbc.update("INSERT INTO schedule (id, show_id, starts_at, sales_close_at, status) VALUES (?, ?, ?, ?, 'ON_SALE')",
				scheduleId, SHOW_ID, tomorrow, tomorrow);
		assertThat(jdbc.update("INSERT INTO schedule_seat (schedule_id, seat_id)"
				+ " SELECT ?, id FROM seat WHERE show_id = ? AND seat_no <= ?", scheduleId, SHOW_ID, seats)).isEqualTo(seats);
	}

	private void lineUp(long scheduleId, int n) {
		for (int i = 1; i <= n; i++) {
			redis.opsForZSet().add(QueueStore.key(scheduleId), String.valueOf(i), i);
		}
	}

	private long activeSize(long scheduleId) {
		Long size = redis.opsForZSet().zCard(QueueStore.activeKey(scheduleId));
		return size == null ? 0 : size;
	}

	private long queueSize(long scheduleId) {
		Long size = redis.opsForZSet().zCard(QueueStore.key(scheduleId));
		return size == null ? 0 : size;
	}

}
