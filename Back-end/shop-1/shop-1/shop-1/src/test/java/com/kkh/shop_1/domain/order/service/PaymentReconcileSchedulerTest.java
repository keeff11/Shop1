package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.order.entity.Order;
import com.kkh.shop_1.domain.order.entity.Payment;
import com.kkh.shop_1.domain.order.entity.PaymentAttemptStatus;
import com.kkh.shop_1.domain.order.entity.PaymentType;
import com.kkh.shop_1.domain.order.repository.PaymentRepository;
import com.kkh.shop_1.domain.user.entity.Address;
import com.kkh.shop_1.domain.user.entity.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PaymentReconcileSchedulerTest {

    @InjectMocks
    private PaymentReconcileScheduler scheduler;

    @Mock
    private PaymentRepository paymentRepository;
    @Mock
    private OrderTxHandler orderTxHandler;
    @Mock
    private PaymentServiceFactory paymentServiceFactory;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private PaymentService paymentService;

    private User user;

    @BeforeEach
    void setUp() {
        user = User.builder().id(1L).nickname("u").build();
        given(paymentServiceFactory.getService(any())).willReturn(paymentService);
    }

    private Payment stalledPayment(Long orderId, Long paymentId) {
        Order order = Order.create(user, mock(Address.class));
        ReflectionTestUtils.setField(order, "id", orderId);
        Payment payment = Payment.ready(order, PaymentType.KAKAO_PAY, 10000);
        ReflectionTestUtils.setField(payment, "id", paymentId);
        ReflectionTestUtils.setField(payment, "tid", "tid-" + paymentId);
        ReflectionTestUtils.setField(payment, "status", PaymentAttemptStatus.APPROVE_PENDING);
        ReflectionTestUtils.setField(payment, "approveRequestedAt", LocalDateTime.now().minusMinutes(5));
        return payment;
    }

    private RLock stubLock(Long orderId, boolean acquired) throws InterruptedException {
        RLock lock = mock(RLock.class);
        given(redissonClient.getLock("ORDER_APPROVE:" + orderId)).willReturn(lock);
        given(lock.tryLock(0, TimeUnit.SECONDS)).willReturn(acquired);
        return lock;
    }

    @Test
    @DisplayName("대상이 없으면 아무것도 하지 않는다")
    void noStalled_DoesNothing() {
        given(paymentRepository.findStalled(eq(PaymentAttemptStatus.APPROVE_PENDING), any())).willReturn(List.of());

        scheduler.reconcileStalledPayments();

        verifyNoInteractions(redissonClient, orderTxHandler);
    }

    @Test
    @DisplayName("승인 요청이 진행 중(락 보유)인 주문은 이번 주기에 건너뛴다")
    void lockHeld_Skips() throws InterruptedException {
        Payment payment = stalledPayment(1L, 10L);
        given(paymentRepository.findStalled(eq(PaymentAttemptStatus.APPROVE_PENDING), any())).willReturn(List.of(payment));
        RLock lock = stubLock(1L, false);

        scheduler.reconcileStalledPayments();

        verify(paymentService, never()).inquire(any());
        verify(lock, never()).unlock();
    }

    @Test
    @DisplayName("PG가 결제 완료면 결제 완료로 확정하고 장바구니를 정리한다")
    void pgPaid_Completes() throws InterruptedException {
        Payment payment = stalledPayment(1L, 10L);
        given(paymentRepository.findStalled(eq(PaymentAttemptStatus.APPROVE_PENDING), any())).willReturn(List.of(payment));
        RLock lock = stubLock(1L, true);
        given(paymentService.inquire(payment)).willReturn(PaymentStatus.PAID);
        given(orderTxHandler.completeOrderPayment(1L, 10L, 1L)).willReturn(true);

        scheduler.reconcileStalledPayments();

        verify(orderTxHandler).completeOrderPayment(1L, 10L, 1L);
        verify(orderTxHandler).clearOrderedCartItems(1L, 1L);
        verify(orderTxHandler, never()).failApproval(anyLong(), anyLong());
        verify(lock).unlock();
    }

    @Test
    @DisplayName("PG에 결제되지 않았으면 결제 시도를 실패 처리하고 홀드로 되돌린다")
    void pgNotPaid_FailsApproval() throws InterruptedException {
        Payment payment = stalledPayment(1L, 10L);
        given(paymentRepository.findStalled(eq(PaymentAttemptStatus.APPROVE_PENDING), any())).willReturn(List.of(payment));
        stubLock(1L, true);
        given(paymentService.inquire(payment)).willReturn(PaymentStatus.NOT_PAID);

        scheduler.reconcileStalledPayments();

        verify(orderTxHandler).failApproval(1L, 10L);
        verify(orderTxHandler, never()).completeOrderPayment(anyLong(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("PG 상태를 알 수 없으면 아무것도 바꾸지 않고 다음 주기에 재시도한다")
    void pgUnknown_NoChange() throws InterruptedException {
        Payment payment = stalledPayment(1L, 10L);
        ReflectionTestUtils.setField(payment, "approveRequestedAt", LocalDateTime.now().minusHours(2)); // 알림 구간
        given(paymentRepository.findStalled(eq(PaymentAttemptStatus.APPROVE_PENDING), any())).willReturn(List.of(payment));
        RLock lock = stubLock(1L, true);
        given(paymentService.inquire(payment)).willReturn(PaymentStatus.UNKNOWN);

        scheduler.reconcileStalledPayments();

        verify(orderTxHandler, never()).completeOrderPayment(anyLong(), anyLong(), anyLong());
        verify(orderTxHandler, never()).failApproval(anyLong(), anyLong());
        verify(lock).unlock();
    }

    @Test
    @DisplayName("한 건 처리 중 오류가 나도 나머지 결제는 계속 처리하고 락은 풀린다")
    void oneFails_OthersContinue() throws InterruptedException {
        Payment first = stalledPayment(1L, 10L);
        Payment second = stalledPayment(2L, 20L);
        given(paymentRepository.findStalled(eq(PaymentAttemptStatus.APPROVE_PENDING), any())).willReturn(List.of(first, second));
        RLock lock1 = stubLock(1L, true);
        stubLock(2L, true);
        given(paymentService.inquire(first)).willReturn(PaymentStatus.PAID);
        willThrow(new RuntimeException("DB 오류")).given(orderTxHandler).completeOrderPayment(1L, 10L, 1L);
        given(paymentService.inquire(second)).willReturn(PaymentStatus.NOT_PAID);

        scheduler.reconcileStalledPayments();

        verify(lock1).unlock();
        verify(orderTxHandler).failApproval(2L, 20L);
    }
}
