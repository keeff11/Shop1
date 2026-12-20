package com.kkh.shop_1.domain.coupon.entity;

import com.kkh.shop_1.domain.user.entity.User;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Builder
public class UserCoupon {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id")
    private User user;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "coupon_id")
    private Coupon coupon;

    private boolean used;

    /**
     * 이 쿠폰을 붙잡고 있는 주문(홀드) id. 주문을 만들 때 예약하고, 결제 완료 시 사용 처리,
     * 홀드가 만료되면 해제한다. 예약이 없으면 두 주문이 같은 쿠폰으로 할인을 받은 뒤 한쪽 결제가 실패한다.
     */
    @Column(name = "reserved_order_id")
    private Long reservedOrderId;

    public void reserve(Long orderId) {
        if (this.used) {
            throw new IllegalStateException("이미 사용된 쿠폰입니다.");
        }
        if (this.reservedOrderId != null) {
            throw new IllegalStateException("다른 주문에서 사용 중인 쿠폰입니다.");
        }
        this.reservedOrderId = orderId;
    }

    public void release(Long orderId) {
        if (!this.used && orderId.equals(this.reservedOrderId)) {
            this.reservedOrderId = null;
        }
    }

    public void markUsed() {
        if (this.used) {
            throw new IllegalStateException("이미 사용된 쿠폰입니다.");
        }
        this.used = true;
    }
}

