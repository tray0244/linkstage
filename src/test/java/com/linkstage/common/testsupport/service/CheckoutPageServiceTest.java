package com.linkstage.common.testsupport.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.linkstage.common.config.TossProperties;

// 결제창 HTML에 클라이언트 키를 넣는 방식만 본다. 키는 가짜 값이다.
class CheckoutPageServiceTest {

	@Test
	void 키_자리에_클라이언트_키를_넣는다() {
		String html = new CheckoutPageService(new TossProperties("", "test_ck_dummy")).page();

		assertThat(html).contains("content=\"test_ck_dummy\"").doesNotContain("{{TOSS_CLIENT_KEY}}");
	}

	@Test
	void 키에_따옴표가_있어도_HTML_속성을_깨지_않게_바꿔_넣는다() {
		String html = new CheckoutPageService(new TossProperties("", "a\"><script>")).page();

		assertThat(html).contains("content=\"a&quot;&gt;&lt;script&gt;\"").doesNotContain("a\"><script>");
	}

	@Test
	void 키가_없으면_빈_값을_넣는다() {
		String html = new CheckoutPageService(new TossProperties("", null)).page();

		assertThat(html).contains("content=\"\"").doesNotContain("{{TOSS_CLIENT_KEY}}");
	}

}
