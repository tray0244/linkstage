package com.linkstage.show;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.linkstage.TestcontainersConfiguration;
import com.linkstage.seat.repository.SeatHoldStore;
import com.linkstage.show.service.ScheduleSeatQueryService;

// 좌석 현황 API가 한 번 읽은 결과를 함께 쓰는지 실제 DB와 Redis로 본다.
// 테스트가 도는 동안 결과가 사라지지 않게 1분 동안 둔다. 시간이 지나는 것은 ScheduleSeatCacheTest가 본다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "app.seat-list.cache-ttl=1m")
class ScheduleSeatCacheApiTest {

	static final long SCHEDULE_ID = 2L;

	static final int PEOPLE = 100;

	@Autowired
	WebApplicationContext context;

	@Autowired
	SeatHoldStore store;

	@Autowired
	StringRedisTemplate redis;

	@MockitoSpyBean
	ScheduleSeatQueryService queryService;

	MockMvc mvc;

	@BeforeEach
	void setUp() {
		mvc = MockMvcBuilders.webAppContextSetup(context).build();
	}

	@AfterEach
	void cleanUp() {
		redis.delete(redis.keys("schedule_seat:{" + SCHEDULE_ID + "}:*"));
		redis.delete(redis.keys("hold_request:{" + SCHEDULE_ID + "}:*"));
	}

	@Test
	void 백_명이_같은_순간에_열어도_좌석은_한_번만_읽고_모두_같은_결과를_받는다() throws Exception {
		List<MockHttpServletResponse> responses = openTogether();

		assertThat(responses).hasSize(PEOPLE).allMatch(response -> response.getStatus() == 200);
		String first = responses.getFirst().getContentAsString();
		assertThat(first).contains("\"seatId\":50");
		for (MockHttpServletResponse response : responses) {
			assertThat(response.getContentAsString()).isEqualTo(first);
		}
		verify(queryService, times(1)).findSeats(SCHEDULE_ID);

		// 그사이 잡힌 좌석은 아직 빈 좌석으로 보인다. 다시 읽지 않았다는 뜻이다.
		assertThat(store.hold(SCHEDULE_ID, List.of(1L), "held")).isTrue();
		assertThat(mvc.perform(get("/api/schedules/{id}/seats", SCHEDULE_ID)).andReturn().getResponse()
			.getContentAsString()).isEqualTo(first);
		verify(queryService, times(1)).findSeats(SCHEDULE_ID);
	}

	List<MockHttpServletResponse> openTogether() throws Exception {
		CountDownLatch ready = new CountDownLatch(PEOPLE);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
		try (ExecutorService pool = Executors.newFixedThreadPool(PEOPLE)) {
			for (int i = 0; i < PEOPLE; i++) {
				futures.add(pool.submit(() -> {
					ready.countDown();
					start.await();
					return mvc.perform(get("/api/schedules/{id}/seats", SCHEDULE_ID)).andReturn().getResponse();
				}));
			}
			assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			List<MockHttpServletResponse> responses = new ArrayList<>();
			for (Future<MockHttpServletResponse> future : futures) {
				responses.add(future.get(30, TimeUnit.SECONDS));
			}
			return responses;
		}
	}

}
