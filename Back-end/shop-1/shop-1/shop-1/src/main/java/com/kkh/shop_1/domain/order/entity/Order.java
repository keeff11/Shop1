package com.kkh.shop_1.domain.order.entity;

import com.kkh.shop_1.domain.user.entity.Address;
import com.kkh.shop_1.domain.user.entity.User;
import jakarta.persistence.*;
import lombok.*;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 *
 * 주문 = 재고 홀드. 주문을 만들 때 재고를 차감하고(홀드), 결제 시도(Payment)는 이 홀드에 여러 번 붙을 수 있다.
 *
 * 상태 흐름:
 *   PAYMENT_PENDING(홀드) ──승인 시작──▶ APPROVING ──PG 승인 확정──▶ PAID
 *        │                                 └──PG 거절──▶ PAYMENT_PENDING(만료 전) / EXPIRED(만료 후)
 *        └──만료 시각 경과──▶ EXPIRED (재고·쿠폰 예약 반환)
 *
 * APPROVING은 "PG 승인을 부르러 간다"는 것을 PG 호출 전에 커밋해 둔 상태다. 이 상태의 주문은 만료 배치가
 * 건드리지 않고, 결제 정합성 배치가 PG에 물어 확정한다.
 *
 */
@Entity
@Table(name = "orders")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Order {

    /** 주문(홀드) 직후 결제 세션을 열지 않으면 재고를 붙잡아 두는 시간 */
    public static final Duration HOLD_TTL = Duration.ofMinutes(15);
    /** 결제 세션을 열 때 보장하는 남은 홀드 시간 (PG 결제창 유효시간보다 길게) */
    public static final Duration PAYMENT_WINDOW = Duration.ofMinutes(20);
    /** 결제 세션을 여러 번 열어도 홀드는 주문 시각부터 이 시간을 넘기지 않는다 */
    public static final Duration MAX_HOLD = Duration.ofMinutes(60);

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

    /** 홀드 만료 시각. 이 시각이 지나도록 결제가 시작되지 않으면 만료 배치가 재고를 돌려놓는다. */
    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private OrderStatus status;

    /** 마지막으로 선택한(결제 완료 시에는 실제로 결제한) 결제 수단 */
    @Enumerated(EnumType.STRING)
    @Column(name = "payment_type")
    private PaymentType paymentType;

    /** 결제 완료된 결제 시도의 PG 거래 ID (조회 화면 표시용. 결제 시도별 값은 Payment에 있다) */
    @Column(name = "tid", unique = true)
    private String tid;

    @Builder(access = AccessLevel.PRIVATE)
    private Order(User user, Address address) {
        this.user = user;
        this.address = address;
        this.status = OrderStatus.PAYMENT_PENDING;
        this.orderDate = LocalDateTime.now();
        this.expiresAt = this.orderDate.plus(HOLD_TTL);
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

    // ===== 홀드 =====

    public boolean isHoldExpired(LocalDateTime now) {
        LocalDateTime deadline = expiresAt != null ? expiresAt : orderDate.plus(HOLD_TTL);
        return !now.isBefore(deadline);
    }

    /** 결제 세션을 열 때 PG 결제창이 열려 있는 동안 홀드가 먼저 만료되지 않도록 늘린다. */
    public void extendHoldForPayment(LocalDateTime now) {
        LocalDateTime wanted = now.plus(PAYMENT_WINDOW);
        LocalDateTime cap = orderDate.plus(MAX_HOLD);
        LocalDateTime target = wanted.isAfter(cap) ? cap : wanted;
        if (expiresAt == null || target.isAfter(expiresAt)) {
            this.expiresAt = target;
        }
    }

    public void expireHold() {
        requireStatus(OrderStatus.PAYMENT_PENDING, "결제 대기 중인 주문만 만료 처리할 수 있습니다.");
        this.status = OrderStatus.EXPIRED;
    }

    // ===== 승인 =====

    public void startApproval() {
        requireStatus(OrderStatus.PAYMENT_PENDING, "결제 대기 중인 주문만 결제 승인을 시작할 수 있습니다.");
        this.status = OrderStatus.APPROVING;
    }

    /**
     * PG가 승인하지 않았을 때 홀드로 되돌린다. 그 사이 홀드가 만료됐으면 EXPIRED로 끝낸다.
     *
     * @return 만료로 끝났으면 true (호출부가 재고·쿠폰을 돌려놓아야 한다)
     */
    public boolean revertApproval(LocalDateTime now) {
        requireStatus(OrderStatus.APPROVING, "승인 중인 주문만 되돌릴 수 있습니다.");
        if (isHoldExpired(now)) {
            this.status = OrderStatus.EXPIRED;
            return true;
        }
        this.status = OrderStatus.PAYMENT_PENDING;
        return false;
    }

    public void completePayment(Payment payment) {
        requireStatus(OrderStatus.APPROVING, "승인 중인 주문만 결제 완료 처리가 가능합니다.");
        this.status = OrderStatus.PAID;
        this.tid = payment.getTid();
        this.paymentType = payment.getPaymentType();
    }

    public void cancel() {
        if (this.status == OrderStatus.DELIVERED) {
            throw new IllegalStateException("이미 배송된 상품은 취소가 불가능합니다.");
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

    private void requireStatus(OrderStatus expected, String message) {
        if (this.status != expected) {
            throw new IllegalStateException(message + " (현재 상태: " + this.status + ")");
        }
    }
}
