package com.linkstage.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TossPropertiesTest {

	@Test
	void toString에는_키_값이_나오지_않는다() {
		TossProperties properties = new TossProperties("test_sk_dummy_value", "test_ck_dummy_value");

		assertThat(properties.secretKey()).isEqualTo("test_sk_dummy_value");
		assertThat(properties.toString()).doesNotContain("test_sk_dummy_value", "test_ck_dummy_value")
			.contains("(있음)");
	}

	@Test
	void 키가_없으면_없음으로_보인다() {
		assertThat(new TossProperties("", null).toString()).contains("secretKey=(없음)", "clientKey=(없음)");
	}

}
