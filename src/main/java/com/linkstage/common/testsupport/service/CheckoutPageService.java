package com.linkstage.common.testsupport.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import com.linkstage.common.config.TossProperties;

import lombok.RequiredArgsConstructor;

// 테스트 전용. 결제 승인을 손으로 시험하는 임시 결제창 HTML을 만든다. local 프로필에서만 Bean이 생긴다.
// 프론트엔드를 따로 만들면 front/payment/checkout.html과 함께 지운다.
@Service
@Profile("local")
@RequiredArgsConstructor
public class CheckoutPageService {

	// jar에 넣지 않으려고 src/main/resources 밖에 둔다. bootRun과 테스트는 레포 루트에서 돌아 이 상대 경로로 찾는다.
	private static final Path PAGE = Path.of("front", "payment", "checkout.html");

	private static final String CLIENT_KEY_SLOT = "{{TOSS_CLIENT_KEY}}";

	private final TossProperties tossProperties;

	// 키 값은 .env에서 읽어 페이지에만 넣는다. 레포 파일에는 쓰지 않는다.
	public String page() {
		String html;
		try {
			html = Files.readString(PAGE, StandardCharsets.UTF_8);
		}
		catch (IOException e) {
			throw new UncheckedIOException("결제창 파일을 읽지 못했습니다: " + PAGE.toAbsolutePath(), e);
		}
		String clientKey = tossProperties.clientKey() == null ? "" : tossProperties.clientKey();
		return html.replace(CLIENT_KEY_SLOT, HtmlUtils.htmlEscape(clientKey));
	}

}
