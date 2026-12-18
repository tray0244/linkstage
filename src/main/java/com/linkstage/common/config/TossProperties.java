package com.linkstage.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

// application.yml의 toss 설정. 값은 레포 루트의 .env(TOSS_SECRET_KEY, TOSS_CLIENT_KEY)에서 온다.
// 레포가 공개라 키 값은 레포 파일에 두지 않는다. 키가 없으면 빈 문자열이고, 앱과 테스트는 그대로 뜬다.
@ConfigurationProperties("toss")
public record TossProperties(String secretKey, String clientKey) {

	// 로그나 예외 메시지에 키 값이 찍히지 않게 있는지만 보인다.
	@Override
	public String toString() {
		return "TossProperties[secretKey=" + mask(secretKey) + ", clientKey=" + mask(clientKey) + "]";
	}

	private static String mask(String key) {
		return key == null || key.isEmpty() ? "(없음)" : "(있음)";
	}

}
