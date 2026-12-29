package com.linkstage.queue.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.queue.dto.QueueResponse;
import com.linkstage.queue.repository.QueueStore;

// 줄 서기와 내 순번 확인이 Redis를 두 번 보는 사이에 배출이 끼는 경우를 일부러 만든다.
// 실제로 끼는 순간은 맞추기 어려워서, QueueStore의 메서드 하나를 바꿔 그 순간을 만들고 서비스의 처리를 본다.
// 시드의 1번 회차(판매 중)를 쓴다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class QueueJoinRaceTest {

	static final long SCHEDULE_ID = 1L;

	@Autowired
	QueueService queueService;

	@Autowired
	StringRedisTemplate redis;

	// 실제 QueueStore를 감싸서 테스트마다 메서드 하나만 바꾼다. isAdmitted는 실제 Redis를 본다.
	@MockitoSpyBean
	QueueStore queueStore;

	@AfterEach
	void cleanUp() {
		redis.delete(List.of(QueueStore.key(SCHEDULE_ID), QueueStore.activeKey(SCHEDULE_ID)));
	}

	@Test
	void 줄_선_직후_배출로_이미_입장했으면_ADMITTED를_준다() {
		// 배출이 끼어든 결과: 회원 1은 줄에서 꺼내져 입장 명단에 있고, join은 순번을 찾지 못했다.
		doAnswer(invocation -> {
			redis.opsForZSet().add(QueueStore.activeKey(SCHEDULE_ID), "1", System.currentTimeMillis() + 300_000);
			return Optional.empty();
		}).when(queueStore).join(eq(SCHEDULE_ID), eq(1L), anyLong());

		assertThat(queueService.join(1L, SCHEDULE_ID)).isEqualTo(QueueResponse.admitted());
	}

	@Test
	void 줄에도_명단에도_없으면_예외를_낸다() {
		doAnswer(invocation -> Optional.empty()).when(queueStore).join(eq(SCHEDULE_ID), eq(1L), anyLong());

		assertThatThrownBy(() -> queueService.join(1L, SCHEDULE_ID)).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void 순번을_묻는_사이에_배출로_입장했으면_404가_아니라_ADMITTED를_준다() {
		long now = System.currentTimeMillis();
		redis.opsForZSet().add(QueueStore.key(SCHEDULE_ID), "1", now - 2);
		redis.opsForZSet().add(QueueStore.key(SCHEDULE_ID), "2", now - 1);
		assertThat(queueStore.isAdmitted(SCHEDULE_ID, 1L, now)).isFalse();
		// 입장 명단을 본 뒤 줄을 보기 직전에 배출이 한 명을 들인다.
		doAnswer(invocation -> {
			assertThat(queueStore.admit(SCHEDULE_ID, now, 1, 1, now + 300_000)).isEqualTo(1);
			return invocation.callRealMethod();
		}).when(queueStore).position(SCHEDULE_ID, 1L);

		assertThat(queueService.myPosition(1L, SCHEDULE_ID)).isEqualTo(QueueResponse.admitted());
		// 들어가지 못한 회원 2는 줄 맨 앞에서 계속 기다린다.
		assertThat(queueService.myPosition(2L, SCHEDULE_ID)).isEqualTo(QueueResponse.waiting(1));
	}

}
