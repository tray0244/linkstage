package com.linkstage.common.config;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

// 토스 API를 부르는 RestClient. 시간 제한은 토스 문서에 권장 값이 없어 정했다.
// 응답 30초: 카드사 응답이 늦을 수 있다. 응답을 못 받으면 조회해야 하므로 너무 짧게 두지 않는다.
@Configuration
public class TossClientConfig {

	static final String BASE_URL = "https://api.tosspayments.com";

	static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

	static final Duration READ_TIMEOUT = Duration.ofSeconds(30);

	@Bean
	RestClient tossRestClient() {
		HttpClient httpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
		JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
		requestFactory.setReadTimeout(READ_TIMEOUT);
		return RestClient.builder().baseUrl(BASE_URL).requestFactory(requestFactory).build();
	}

}
