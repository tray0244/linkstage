package com.linkstage.payment.entity;

// 대사 배치가 결제 하나의 확인을 끝낸 결과. payment.reconcile_result에 적는다.
public enum ReconcileResult {

	// 토스와 우리 DB가 같다
	MATCHED,

	// 돈이 나갔는데 예매가 없어 배치가 환불했다
	REFUNDED,

	// 토스에서는 환불됐는데 예매가 남았다. 사람이 처리한다.
	RESERVATION_REMAINS

}
