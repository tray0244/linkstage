package com.linkstage;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

// 컨텍스트마다 컨테이너를 띄우면 Docker 메모리가 모자라 MySQL이 꺼진다. 모든 컨텍스트가 한 벌을 함께 쓴다.
// 컨테이너를 빈으로 두면 컨텍스트 하나가 닫힐 때 Spring Boot가 꺼 버리므로, 접속 주소만 넘긴다.
// JVM이 끝나면 Testcontainers가 지운다.
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"));

	private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7"))
		.withExposedPorts(6379);

	static {
		MYSQL.start();
		REDIS.start();
	}

	@Bean
	DynamicPropertyRegistrar containerProperties() {
		return registry -> {
			registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
			registry.add("spring.datasource.username", MYSQL::getUsername);
			registry.add("spring.datasource.password", MYSQL::getPassword);
			registry.add("spring.data.redis.host", REDIS::getHost);
			registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
		};
	}

}
