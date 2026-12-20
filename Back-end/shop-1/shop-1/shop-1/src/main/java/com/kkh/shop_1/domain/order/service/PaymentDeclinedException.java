package com.kkh.shop_1.domain.order.service;

/**
 *
 * PG가 승인 요청에 "승인하지 않았다"고 분명히 답한 경우 (카드 거절, 잘못된 요청, 주문 불일치로 즉시 취소 등).
 *
 * 타임아웃·5xx·응답 파싱 실패처럼 PG에서 실제로 무슨 일이 있었는지 모르는 경우와 구분하기 위해 쓴다.
 * 모르는 경우에는 결제를 APPROVE_PENDING으로 남겨 두고 결제 정합성 배치가 PG에 물어 확정한다.
 *
 */
public class PaymentDeclinedException extends RuntimeException {

    public PaymentDeclinedException(String message) {
        super(message);
    }

    public PaymentDeclinedException(String message, Throwable cause) {
        super(message, cause);
    }
}
