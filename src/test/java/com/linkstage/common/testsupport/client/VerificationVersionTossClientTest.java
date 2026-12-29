package com.linkstage.common.testsupport.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.linkstage.payment.client.TossPayment;
import com.linkstage.payment.client.TossPaymentException;

// 가짜 토스의 답. Spring을 띄우지 않고 확인한다.
class VerificationVersionTossClientTest {

	private final VerificationVersionTossClient toss = new VerificationVersionTossClient();

	@Test
	void 승인한_결제는_주문_번호로도_paymentKey로도_같은_금액의_DONE이다() {
		toss.confirm("vv-1", "order-1", 110000);
		TossPayment confirmed = toss.confirm("vv-2", "order-2", 88000);

		assertThat(confirmed.status()).isEqualTo("DONE");
		assertThat(confirmed.totalAmount()).isEqualTo(88000);
		assertThat(toss.findByOrderId("order-2")).contains(confirmed);
		assertThat(toss.find("vv-2")).isEqualTo(confirmed);
	}

	@Test
	void 같은_주문을_다시_승인하면_처음_결과를_준다() {
		TossPayment first = toss.confirm("vv-1", "order-1", 110000);

		assertThat(toss.confirm("vv-1", "order-1", 110000)).isSameAs(first);
	}

	@Test
	void 승인하지_않은_주문은_비어_있고_없는_paymentKey는_예외다() {
		toss.confirm("vv-1", "order-1", 110000);

		assertThat(toss.findByOrderId("order-2")).isEmpty();
		assertThatThrownBy(() -> toss.find("vv-2")).isInstanceOf(TossPaymentException.class);
	}

	@Test
	void 취소하면_CANCELED이고_남은_돈이_0이며_다른_결제는_그대로다() {
		toss.confirm("vv-1", "order-1", 110000);
		TossPayment other = toss.confirm("vv-2", "order-2", 88000);

		toss.cancel("vv-1", "예매 확정 실패로 자동 취소");

		assertThat(toss.findByOrderId("order-1")).get().satisfies(payment -> {
			assertThat(payment.status()).isEqualTo("CANCELED");
			assertThat(payment.balanceAmount()).isZero();
		});
		assertThat(toss.findByOrderId("order-2")).contains(other);
	}

}
