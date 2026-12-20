package com.kkh.shop_1.domain.order.entity;

/**
 *
 * 결제 시도(Payment) 한 건의 상태. (PG 조회 결과인 service.PaymentStatus와는 다르다)
 *
 *   READY ──승인 시작(PG 호출 전 커밋)──▶ APPROVE_PENDING ──▶ APPROVED / FAILED
 *     ├──PG 준비 실패──▶ FAILED
 *     └──새 결제 세션을 열었거나 홀드 만료──▶ ABANDONED
 *
 */
public enum PaymentAttemptStatus {
    READY,
    APPROVE_PENDING,
    APPROVED,
    FAILED,
    ABANDONED
}
