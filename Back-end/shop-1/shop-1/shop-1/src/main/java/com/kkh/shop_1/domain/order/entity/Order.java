package com.kkh.shop_1.domain.order.entity;

import com.kkh.shop_1.domain.user.entity.Address;
import com.kkh.shop_1.domain.user.entity.User;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "orders")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "order_id")
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "address_id", nullable = false)
    private Address address;

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<OrderItem> orderItems = new ArrayList<>();

    @Column(nullable = false, updatable = false)
    private LocalDateTime orderDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "payment_type")
    private PaymentType paymentType;

    @Column(name = "tid", unique = true)
    private String tid;

    /**
     * 승인 단계에서 PG가 돌려준 결제 식별값 (네이버 paymentId, 토스 paymentKey).
     * PG 승인을 호출하기 "전에" 커밋해 두어야, 승인 직후 서버가 죽어도 정합성 배치가 이 값으로 PG 상태를 조회할 수 있다.
     * (네이버는 준비 단계의 reserveId(tid)로는 결제 내역 조회가 되지 않는다.)
     */
    @Column(name = "pg_payment_key")
    private String pgPaymentKey;

    @Builder(access = AccessLevel.PRIVATE)
    private Order(User user, Address address) {
        this.user = user;
        this.address = address;
        this.status = OrderStatus.PAYMENT_PENDING;
        this.orderDate = LocalDateTime.now();
    }

    public static Order create(User user, Address address) {
        return Order.builder()
                .user(user)
                .address(address)
                .build();
    }

    public void setPaymentType(PaymentType paymentType) {
        this.paymentType = paymentType;
    }

    public void assignUser(User user) {
        this.user = user;
    }

    public void addOrderItem(OrderItem orderItem) {
        this.orderItems.add(orderItem);
        orderItem.assignOrder(this);
    }

    public void recordPgPaymentKey(String pgPaymentKey) {
        if (pgPaymentKey != null && !pgPaymentKey.isBlank()) {
            this.pgPaymentKey = pgPaymentKey;
        }
    }

    public void completePayment(String tid) {
        if (this.status != OrderStatus.PAYMENT_PENDING) {
            throw new IllegalStateException("결제 대기 중인 주문만 결제 완료 처리가 가능합니다.");
        }
        this.status = OrderStatus.PAID;
        if (tid != null) this.tid = tid;
    }

    public void cancel() {
        if (this.status == OrderStatus.DELIVERED) {
            throw new IllegalStateException("이미 배송된 상품은 취소가 불가능합니다.");
        }
        this.status = OrderStatus.CANCELLED;
        this.orderItems.forEach(OrderItem::cancel);
    }

    public void failPayment() {
        if (this.status != OrderStatus.PAYMENT_PENDING) {
            throw new IllegalStateException("결제 대기 상태의 주문만 실패 처리가 가능합니다.");
        }
        this.status = OrderStatus.CANCELLED;
        this.orderItems.forEach(OrderItem::cancel);
    }

    public int getTotalAmount() {
        return orderItems.stream().mapToInt(OrderItem::getTotalPrice).sum();
    }

    public int getTotalQuantity() {
        return orderItems.stream().mapToInt(OrderItem::getQuantity).sum();
    }

    public void updateTid(String tid) {
        this.tid = tid;
    }
}