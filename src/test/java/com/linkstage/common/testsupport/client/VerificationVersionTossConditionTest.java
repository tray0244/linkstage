package com.linkstage.common.testsupport.client;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import com.linkstage.common.config.TossClientConfig;
import com.linkstage.common.config.TossProperties;
import com.linkstage.payment.client.TossPaymentClient;

// 가짜 토스가 켜지는 조건. application.yml과 application-local.yml을 그대로 읽고, 토스와 관련된 Bean만 띄운다.
class VerificationVersionTossConditionTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withInitializer(new ConfigDataApplicationContextInitializer())
		.withUserConfiguration(TossBeans.class);

	@Test
	void local에서도_평소에는_꺼져_있고_진짜_토스를_쓴다() {
		runner.withSystemProperties("spring.profiles.active=local").run(context -> {
			assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("local");
			assertThat(context.getEnvironment().getProperty("toss.verification-version")).isEqualTo("false");
			assertThat(context).doesNotHaveBean(VerificationVersionTossClient.class);
			assertThat(context.getBean(TossPaymentClient.class).getClass()).isEqualTo(TossPaymentClient.class);
		});
	}

	@Test
	void local에서_켜면_가짜_토스를_쓴다() {
		runner.withSystemProperties("spring.profiles.active=local")
			.withPropertyValues("toss.verification-version=true")
			.run(context -> assertThat(context.getBean(TossPaymentClient.class))
				.isInstanceOf(VerificationVersionTossClient.class));
	}

	@Test
	void local이_아니면_켜도_진짜_토스를_쓴다() {
		runner.withSystemProperties("spring.profiles.active=prod")
			.withPropertyValues("toss.verification-version=true")
			.run(context -> {
				assertThat(context.getEnvironment().getActiveProfiles()).containsExactly("prod");
				assertThat(context).doesNotHaveBean(VerificationVersionTossClient.class);
				assertThat(context.getBean(TossPaymentClient.class).getClass()).isEqualTo(TossPaymentClient.class);
			});
	}

	@Configuration
	@EnableConfigurationProperties(TossProperties.class)
	@Import({ TossClientConfig.class, TossPaymentClient.class, VerificationVersionTossClient.class })
	static class TossBeans {

	}

}
