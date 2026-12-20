package com.kkh.shop_1.domain.order.entity;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@Getter
@RequiredArgsConstructor
public enum OrderStatus {

    /** 재고 홀드 중. 결제 세션을 열고 다시 시도할 수 있다. */
    PAYMENT_PENDING("결제 대기"),
    /** PG 승인을 호출하러 간 상태(호출 전에 커밋). 결제 정합성 배치가 PG에 물어 확정한다. */
    APPROVING("결제 확인 중"),
    PAID("결제 완료"),
    /** 홀드 만료로 재고·쿠폰 예약을 돌려놓은 주문 */
    EXPIRED("결제 기한 만료"),
    CANCELLED("주문 취소"),
    SHIPPING("배송 중"),
    DELIVERED("배송 완료"),
    CANCELED("결제 취소");

    private final String description;
}