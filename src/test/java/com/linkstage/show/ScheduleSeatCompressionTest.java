package com.linkstage.show;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import com.linkstage.TestcontainersConfiguration;

// 압축은 톰캣이 한다. MockMvc는 톰캣을 거치지 않으므로 실제로 서버를 띄워 확인한다.
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ScheduleSeatCompressionTest {

	static final long SCHEDULE_ID = 2L;

	@LocalServerPort
	int port;

	@Test
	void 압축을_받을_수_있다고_알리면_같은_내용을_더_작게_준다() throws Exception {
		HttpResponse<byte[]> plain = seats(null);
		HttpResponse<byte[]> gzip = seats("gzip");

		assertThat(plain.statusCode()).isEqualTo(200);
		assertThat(plain.headers().firstValue("Content-Encoding")).isEmpty();
		assertThat(new String(plain.body(), StandardCharsets.UTF_8)).contains("\"seatId\":50");

		assertThat(gzip.statusCode()).isEqualTo(200);
		assertThat(gzip.headers().firstValue("Content-Encoding")).hasValue("gzip");
		assertThat(gzip.body().length).isLessThan(plain.body().length);
		try (GZIPInputStream body = new GZIPInputStream(new ByteArrayInputStream(gzip.body()))) {
			assertThat(body.readAllBytes()).isEqualTo(plain.body());
		}
	}

	HttpResponse<byte[]> seats(String acceptEncoding) throws Exception {
		HttpRequest.Builder request = HttpRequest
			.newBuilder(URI.create("http://localhost:" + port + "/api/schedules/" + SCHEDULE_ID + "/seats"));
		if (acceptEncoding != null) {
			request.header("Accept-Encoding", acceptEncoding);
		}
		try (HttpClient client = HttpClient.newHttpClient()) {
			return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
		}
	}

}
