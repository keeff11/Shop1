package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.order.entity.OrderStatus;
import com.kkh.shop_1.domain.order.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 *
 * 홀드 만료 배치. 결제 대기(PAYMENT_PENDING) 상태로 만료 시각이 지난 주문을 EXPIRED로 바꾸고 재고·쿠폰 예약을 돌려놓는다.
 *
 * APPROVING(승인을 부르러 간) 주문은 대상이 아니다 — 그 주문은 결제 정합성 배치가 PG에 물어 확정한다.
 * PG에 묻지 않는 이유와 동시성 처리는 OrderTxHandler.expireHold 참고.
 *
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HoldExpiryScheduler {

    private final OrderRepository orderRepository;
    private final OrderTxHandler orderTxHandler;

    @Scheduled(fixedDelay = 60_000L) // 1분마다
    public void expireHolds() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> expiredIds = orderRepository.findExpiredHoldIds(OrderStatus.PAYMENT_PENDING, now);
        if (expiredIds.isEmpty()) {
            return;
        }

        log.info("홀드 만료 대상 주문 {}건", expiredIds.size());
        for (Long orderId : expiredIds) {
            try {
                orderTxHandler.expireHold(orderId);
            } catch (Exception e) {
                log.error("홀드 만료 처리 중 오류가 발생했습니다. orderId={}", orderId, e);
            }
        }
    }
}
