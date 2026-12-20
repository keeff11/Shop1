package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.order.entity.OrderStatus;
import com.kkh.shop_1.domain.order.repository.OrderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class HoldExpirySchedulerTest {

    @InjectMocks
    private HoldExpiryScheduler scheduler;

    @Mock
    private OrderRepository orderRepository;
    @Mock
    private OrderTxHandler orderTxHandler;

    @Test
    @DisplayName("결제 대기(PAYMENT_PENDING) 주문 중 만료 시각이 현재보다 이전인 것만 조회한다")
    void queriesPendingHoldsOnly() {
        given(orderRepository.findExpiredHoldIds(eq(OrderStatus.PAYMENT_PENDING), any())).willReturn(List.of());

        LocalDateTime before = LocalDateTime.now();
        scheduler.expireHolds();

        ArgumentCaptor<LocalDateTime> now = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(orderRepository).findExpiredHoldIds(eq(OrderStatus.PAYMENT_PENDING), now.capture());
        assertThat(now.getValue()).isAfterOrEqualTo(before);
        verifyNoInteractions(orderTxHandler);
    }

    @Test
    @DisplayName("만료 대상 주문마다 홀드를 만료시키고, 한 건이 실패해도 나머지는 계속 처리한다")
    void expiresEach_ContinuesOnFailure() {
        given(orderRepository.findExpiredHoldIds(eq(OrderStatus.PAYMENT_PENDING), any())).willReturn(List.of(1L, 2L, 3L));
        willThrow(new RuntimeException("락 대기 초과")).given(orderTxHandler).expireHold(2L);

        scheduler.expireHolds();

        verify(orderTxHandler).expireHold(1L);
        verify(orderTxHandler).expireHold(2L);
        verify(orderTxHandler).expireHold(3L);
    }
}
