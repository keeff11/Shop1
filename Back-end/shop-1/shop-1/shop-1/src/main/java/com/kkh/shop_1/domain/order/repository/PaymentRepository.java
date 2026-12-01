package com.kkh.shop_1.domain.order.repository;

import com.kkh.shop_1.domain.order.entity.Payment;
import com.kkh.shop_1.domain.order.entity.PaymentAttemptStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface PaymentRepository extends JpaRepository<Payment, Long> {

    List<Payment> findByOrder_IdAndStatus(Long orderId, PaymentAttemptStatus status);

    /**
     * 결제 정합성 배치용: PG 승인을 부르러 간 뒤 일정 시간이 지나도록 결과가 반영되지 않은 결제 시도.
     */
    @Query("SELECT p FROM Payment p JOIN FETCH p.order o JOIN FETCH o.user " +
            "WHERE p.status = :status AND p.approveRequestedAt < :threshold")
    List<Payment> findStalled(@Param("status") PaymentAttemptStatus status,
                              @Param("threshold") LocalDateTime threshold);
}
