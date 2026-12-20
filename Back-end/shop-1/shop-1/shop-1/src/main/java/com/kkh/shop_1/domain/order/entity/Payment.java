package com.kkh.shop_1.domain.order.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 *
 * 결제 시도(결제 세션). 하나의 주문(홀드)에 여러 번 생길 수 있다.
 * PG 준비가 실패하거나 결제창에서 이탈해도 주문은 그대로 두고, 새 결제 시도를 만들어 다시 결제한다.
 *
 */
@Entity
@Table(name = "payment", indexes = {
        @Index(name = "idx_payment_order", columnList = "order_id"),
        @Index(name = "idx_payment_status_requested", columnList = "status, approve_requested_at")
})
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Payment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "payment_id")
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", nullable = false)
    private Order order;

    @Enumerated(EnumType.STRING)
    @Column(name = "payment_type", nullable = false, length = 20)
    private PaymentType paymentType;

    /** 결제창을 열 때 서버가 확정한 금액. 승인 요청도 이 값으로 한다. */
    @Column(nullable = false)
    private int amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentAttemptStatus status;

    /** PG 준비 단계 식별값: 카카오 tid, 네이버 reserveId, 토스 orderId(ORDER_{주문}_{시각}) */
    @Column(name = "tid", unique = true)
    private String tid;

    /** PG 승인 단계 식별값: 네이버 paymentId, 토스 paymentKey. 승인 호출 전에 저장해 정합성 배치의 조회 키로 쓴다. */
    @Column(name = "pg_payment_key")
    private String pgPaymentKey;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "approve_requested_at")
    private LocalDateTime approveRequestedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    private Payment(Order order, PaymentType paymentType, int amount) {
        this.order = order;
        this.paymentType = paymentType;
        this.amount = amount;
        this.status = PaymentAttemptStatus.READY;
        this.createdAt = LocalDateTime.now();
    }

    public static Payment ready(Order order, PaymentType paymentType, int amount) {
        if (paymentType == null) {
            throw new IllegalArgumentException("결제 수단을 선택해주세요.");
        }
        return new Payment(order, paymentType, amount);
    }

    public void attachTid(String tid) {
        requireStatus(PaymentAttemptStatus.READY, "준비 중인 결제에만 PG 거래 ID를 붙일 수 있습니다.");
        this.tid = tid;
    }

    public void markReadyFailed() {
        requireStatus(PaymentAttemptStatus.READY, "준비 중인 결제만 준비 실패로 처리할 수 있습니다.");
        this.status = PaymentAttemptStatus.FAILED;
        this.completedAt = LocalDateTime.now();
    }

    public void abandon() {
        if (this.status == PaymentAttemptStatus.READY) {
            this.status = PaymentAttemptStatus.ABANDONED;
            this.completedAt = LocalDateTime.now();
        }
    }

    public void startApproval(String pgPaymentKey, LocalDateTime now) {
        requireStatus(PaymentAttemptStatus.READY, "이미 처리됐거나 새 결제로 대체된 결제입니다. 다시 결제해주세요.");
        if (this.tid == null) {
            throw new IllegalStateException("결제 준비가 끝나지 않은 결제입니다.");
        }
        if (pgPaymentKey != null && !pgPaymentKey.isBlank()) {
            this.pgPaymentKey = pgPaymentKey;
        }
        this.status = PaymentAttemptStatus.APPROVE_PENDING;
        this.approveRequestedAt = now;
    }

    public void approve() {
        requireStatus(PaymentAttemptStatus.APPROVE_PENDING, "승인 대기 중인 결제만 승인 처리할 수 있습니다.");
        this.status = PaymentAttemptStatus.APPROVED;
        this.completedAt = LocalDateTime.now();
    }

    public void failApproval() {
        requireStatus(PaymentAttemptStatus.APPROVE_PENDING, "승인 대기 중인 결제만 실패 처리할 수 있습니다.");
        this.status = PaymentAttemptStatus.FAILED;
        this.completedAt = LocalDateTime.now();
    }

    public boolean belongsTo(Long orderId) {
        return this.order != null && this.order.getId() != null && this.order.getId().equals(orderId);
    }

    private void requireStatus(PaymentAttemptStatus expected, String message) {
        if (this.status != expected) {
            throw new IllegalStateException(message + " (현재 상태: " + this.status + ")");
        }
    }
}
