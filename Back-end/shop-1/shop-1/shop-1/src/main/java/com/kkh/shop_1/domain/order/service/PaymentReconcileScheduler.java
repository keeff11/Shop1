package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.order.entity.Payment;
import com.kkh.shop_1.domain.order.entity.PaymentAttemptStatus;
import com.kkh.shop_1.domain.order.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 *
 * 결제 정합성 배치. PG 승인을 부르러 간(APPROVE_PENDING) 뒤 결과가 DB에 반영되지 못한 결제 시도를 찾아
 * PG 기준의 실제 상태로 확정한다. (승인 직후 서버 장애, PG 타임아웃, DB 반영 실패 등)
 *
 * PG 조회(외부 I/O)는 트랜잭션 밖에서 하고, DB 반영만 OrderTxHandler의 짧은 트랜잭션으로 한다.
 *
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaymentReconcileScheduler {

    /** 정상 승인 요청이 이보다 오래 걸리진 않는다고 보고, 이 시간을 넘긴 APPROVE_PENDING만 본다. */
    static final Duration STALE_THRESHOLD = Duration.ofMinutes(1);
    /** 이 시간이 지나도 PG 상태를 확정하지 못하면 사람이 봐야 한다. */
    static final Duration ALERT_THRESHOLD = Duration.ofHours(1);

    private final PaymentRepository paymentRepository;
    private final OrderTxHandler orderTxHandler;
    private final PaymentServiceFactory paymentServiceFactory;
    private final RedissonClient redissonClient;

    @Scheduled(fixedDelay = 60_000L) // 1분마다
    public void reconcileStalledPayments() {
        LocalDateTime now = LocalDateTime.now();
        List<Payment> stalled = paymentRepository.findStalled(PaymentAttemptStatus.APPROVE_PENDING, now.minus(STALE_THRESHOLD));
        if (stalled.isEmpty()) {
            return;
        }

        log.warn("결제 정합성 점검: 승인 결과가 반영되지 않은 결제 {}건", stalled.size());
        stalled.forEach(payment -> reconcile(payment, now));
    }

    private void reconcile(Payment payment, LocalDateTime now) {
        Long orderId = payment.getOrder().getId();
        // 승인 요청과 같은 주문 단위 락. 승인 요청이 아직 PG 응답을 기다리는 중이면 이번 주기는 건너뛴다.
        RLock approveLock = redissonClient.getLock("ORDER_APPROVE:" + orderId);
        boolean isLocked = false;
        try {
            isLocked = approveLock.tryLock(0, TimeUnit.SECONDS);
            if (!isLocked) {
                log.info("결제 승인이 진행 중인 주문이라 이번 주기는 건너뜁니다. orderId={}", orderId);
                return;
            }
            doReconcile(payment, orderId, now);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // 한 건 처리 중 오류가 나도 나머지 결제 처리에 영향이 없도록 여기서 잡는다.
            log.error("결제 정합성 점검 중 오류가 발생했습니다. orderId={}, paymentId={}", orderId, payment.getId(), e);
        } finally {
            if (isLocked) {
                approveLock.unlock();
            }
        }
    }

    private void doReconcile(Payment payment, Long orderId, LocalDateTime now) {
        PaymentStatus pgStatus = paymentServiceFactory.getService(payment.getPaymentType()).inquire(payment);
        Long userId = payment.getOrder().getUser().getId();

        switch (pgStatus) {
            case PAID -> {
                log.warn("PG는 결제 완료인데 DB엔 반영되지 않은 결제를 확정합니다. orderId={}, paymentId={}", orderId, payment.getId());
                if (orderTxHandler.completeOrderPayment(orderId, payment.getId(), userId)) {
                    clearCartQuietly(orderId, userId);
                }
            }
            case NOT_PAID -> {
                log.info("PG에 결제되지 않은 결제입니다. 결제 시도를 실패 처리하고 홀드로 되돌립니다. orderId={}, paymentId={}", orderId, payment.getId());
                orderTxHandler.failApproval(orderId, payment.getId());
            }
            case UNKNOWN -> {
                LocalDateTime requestedAt = payment.getApproveRequestedAt();
                if (requestedAt != null && requestedAt.isBefore(now.minus(ALERT_THRESHOLD))) {
                    log.error("[수동 확인 필요] {}시간 넘게 PG 결제 상태를 확정하지 못했습니다. orderId={}, paymentId={}, tid={}",
                            ALERT_THRESHOLD.toHours(), orderId, payment.getId(), payment.getTid());
                } else {
                    log.warn("PG 결제 상태를 확정할 수 없습니다. 다음 주기에 재시도합니다. orderId={}, paymentId={}", orderId, payment.getId());
                }
            }
        }
    }

    private void clearCartQuietly(Long orderId, Long userId) {
        try {
            orderTxHandler.clearOrderedCartItems(orderId, userId);
        } catch (Exception e) {
            log.error("장바구니 정리 실패 (결제는 완료됨). orderId={}", orderId, e);
        }
    }
}
