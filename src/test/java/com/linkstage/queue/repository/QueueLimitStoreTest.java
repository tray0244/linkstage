package com.linkstage.queue.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.linkstage.common.config.QueueProperties;
import com.linkstage.show.repository.ScheduleSeatRepository;

// Spring을 띄우지 않고 계산만 확인한다. 실제 설정 값과 DB로는 QueueAdmitSchedulerTest가 확인한다.
class QueueLimitStoreTest {

	@ParameterizedTest(name = "{0}석이면 {1}명", quoteTextArguments = false)
	@CsvSource({ "0, 150", "500, 150", "1500, 150", "1509, 150", "1510, 151", "3000, 300", "7500, 750", "7510, 750",
			"10000, 750" })
	void 정원은_좌석_수의_10퍼센트이고_150명에서_750명_사이다(long seats, int capacity) {
		ScheduleSeatRepository seatRepository = mock();
		when(seatRepository.countByScheduleId(1L)).thenReturn(seats);
		QueueLimitStore store = new QueueLimitStore(new QueueProperties(true, 10, 150, 750, Duration.ofMinutes(5)),
				seatRepository);

		assertThat(store.capacity(1L)).isEqualTo(capacity);
	}

}
