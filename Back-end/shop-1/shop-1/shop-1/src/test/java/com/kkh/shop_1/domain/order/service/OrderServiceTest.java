package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.item.entity.Item;
import com.kkh.shop_1.domain.item.entity.ItemCategory;
import com.kkh.shop_1.domain.item.entity.ItemStatus;
import com.kkh.shop_1.domain.order.dto.OrderApproveDTO;
import com.kkh.shop_1.domain.order.dto.OrderDetailDTO;
import com.kkh.shop_1.domain.order.dto.OrderRequestDTO;
import com.kkh.shop_1.domain.order.dto.OrderResponseDTO;
import com.kkh.shop_1.domain.order.dto.PaymentApproveRequestDTO;
import com.kkh.shop_1.domain.order.dto.PaymentReadyRequestDTO;
import com.kkh.shop_1.domain.order.dto.PaymentReadyResponseDTO;
import com.kkh.shop_1.domain.order.dto.PaymentSessionRequestDTO;
import com.kkh.shop_1.domain.order.dto.PaymentSessionResponseDTO;
import com.kkh.shop_1.domain.order.entity.Order;
import com.kkh.shop_1.domain.order.entity.OrderItem;
import com.kkh.shop_1.domain.order.entity.OrderStatus;
import com.kkh.shop_1.domain.order.entity.Payment;
import com.kkh.shop_1.domain.order.entity.PaymentType;
import com.kkh.shop_1.domain.order.repository.OrderRepository;
import com.kkh.shop_1.domain.user.entity.Address;
import com.kkh.shop_1.domain.user.entity.User;
import com.kkh.shop_1.domain.user.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderServiceTest {

    @InjectMocks
    private OrderService orderService;

    @Mock
    private UserService userService;

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private PaymentServiceFactory paymentServiceFactory;

    @Mock
    private OrderTxHandler orderTxHandler;

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private PaymentService paymentService;

    private User user;
    private Address address;
    private Item item;

    @BeforeEach
    void setUp() {
        user = User.builder().id(1L).nickname("testUser").build();
        address = Address.create(user, "12345", "Test Road", "101", "홍길동", "010-1234-5678");
        ReflectionTestUtils.setField(address, "id", 1L);
        item = Item.builder()
                .id(1L)
                .name("Test Item")
                .price(10000)
                .quantity(100)
                .itemCategory(ItemCategory.OTHERS)
                .status(ItemStatus.SELLING)
                .build();
    }

    @AfterEach
    void tearDown() {
        // InterruptedException 재현 테스트에서 세운 인터럽트 플래그가 다른 테스트로 새지 않도록 정리
        Thread.interrupted();
    }

    private Order buildOrder(Long orderId, int quantity) {
        Order order = Order.create(user, address);
        ReflectionTestUtils.setField(order, "id", orderId);
        order.addOrderItem(OrderItem.create(item, quantity));
        return order;
    }

    private Payment buildPayment(Order order, Long paymentId, PaymentType type, String tid) {
        Payment payment = Payment.ready(order, type, order.getTotalAmount());
        ReflectionTestUtils.setField(payment, "id", paymentId);
        ReflectionTestUtils.setField(payment, "tid", tid);
        return payment;
    }

    private OrderRequestDTO buildRequestDTO() {
        OrderRequestDTO.ItemOrder itemOrder = OrderRequestDTO.ItemOrder.builder()
                .itemId(1L)
                .quantity(2)
                .build();
        return OrderRequestDTO.builder()
                .addressId(1L)
                .itemOrders(Collections.singletonList(itemOrder))
                .paymentType(PaymentType.KAKAO_PAY)
                .build();
    }

    private RLock stubMultiLock(boolean acquired) throws InterruptedException {
        RLock itemLock = mock(RLock.class);
        RLock multiLock = mock(RLock.class);
        given(redissonClient.getLock(anyString())).willReturn(itemLock);
        given(redissonClient.getMultiLock(any(RLock[].class))).willReturn(multiLock);
        given(multiLock.tryLock(10, 5, TimeUnit.SECONDS)).willReturn(acquired);
        return multiLock;
    }

    private RLock stubApproveLock(Long orderId) throws InterruptedException {
        RLock approveLock = mock(RLock.class);
        given(redissonClient.getLock("ORDER_APPROVE:" + orderId)).willReturn(approveLock);
        given(approveLock.tryLock(10, TimeUnit.SECONDS)).willReturn(true);
        return approveLock;
    }

    // ===================================================================== ① 홀드

    @Nested
    @DisplayName("holdOrder() - 재고 홀드")
    class HoldOrderTest {

        @Test
        @DisplayName("재고 홀드(주문 생성)만 하고 PG는 부르지 않는다")
        void holdOrder_Success_DoesNotCallPg() throws InterruptedException {
            // given
            OrderRequestDTO requestDTO = buildRequestDTO();
            Order order = buildOrder(100L, 2);
            RLock multiLock = stubMultiLock(true);

            given(userService.findById(1L)).willReturn(user);
            given(orderTxHandler.getOrCreateAddress(eq(user), eq(requestDTO))).willReturn(address);
            given(orderTxHandler.createOrder(eq(user), eq(address), eq(requestDTO))).willReturn(order);

            // when
            OrderResponseDTO response = orderService.holdOrder(1L, requestDTO);

            // then
            assertThat(response.getOrderId()).isEqualTo(100L);
            assertThat(response.getStatus()).isEqualTo(OrderStatus.PAYMENT_PENDING.name());
            assertThat(response.getTotalAmount()).isEqualTo(20000);
            assertThat(response.getExpiresAt()).isNotNull();
            verify(multiLock).unlock();
            verify(paymentServiceFactory, never()).getService(any());
            verify(orderTxHandler, never()).openPaymentSession(anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("상품을 찾을 수 없으면 예외가 전파되고 락은 풀린다")
        void holdOrder_ItemNotFound_PropagatesException() throws InterruptedException {
            // given
            OrderRequestDTO requestDTO = buildRequestDTO();
            RLock multiLock = stubMultiLock(true);

            given(userService.findById(1L)).willReturn(user);
            given(orderTxHandler.getOrCreateAddress(eq(user), eq(requestDTO))).willReturn(address);
            given(orderTxHandler.createOrder(eq(user), eq(address), eq(requestDTO)))
                    .willThrow(new IllegalArgumentException("상품 없음 ID: 1"));

            // when & then
            assertThatThrownBy(() -> orderService.holdOrder(1L, requestDTO))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("상품 없음");

            verify(multiLock).unlock();
        }

        @Test
        @DisplayName("Redisson 멀티락 획득에 실패하면 IllegalStateException을 던진다")
        void holdOrder_MultiLockAcquireFailed_Throws() throws InterruptedException {
            // given
            OrderRequestDTO requestDTO = buildRequestDTO();
            RLock multiLock = stubMultiLock(false);
            given(userService.findById(1L)).willReturn(user);

            // when & then
            assertThatThrownBy(() -> orderService.holdOrder(1L, requestDTO))
                    .isInstanceOf(IllegalStateException.class);

            verify(orderTxHandler, never()).createOrder(any(), any(), any());
            verify(multiLock, never()).unlock();
        }
    }

    // ===================================================================== ② 결제 세션

    @Nested
    @DisplayName("openPaymentSession() - 결제 세션")
    class OpenPaymentSessionTest {

        private PaymentSessionRequestDTO sessionRequest() {
            return PaymentSessionRequestDTO.builder()
                    .paymentType(PaymentType.KAKAO_PAY)
                    .approvalUrl("http://localhost/orders/success?orderId={orderId}&sessionId={sessionId}")
                    .cancelUrl("http://localhost/cancel")
                    .failUrl("http://localhost/fail")
                    .build();
        }

        @Test
        @DisplayName("결제 시도를 만들고 PG를 준비한 뒤 tid를 붙이며, approvalUrl의 {orderId}/{sessionId}를 치환한다")
        void openPaymentSession_Success() {
            // given
            Order order = buildOrder(100L, 2);
            Payment payment = buildPayment(order, 7L, PaymentType.KAKAO_PAY, null);

            given(userService.findById(1L)).willReturn(user);
            given(orderTxHandler.openPaymentSession(100L, 1L, PaymentType.KAKAO_PAY)).willReturn(payment);
            given(orderRepository.findByIdWithFetch(100L)).willReturn(Optional.of(order));
            given(paymentServiceFactory.getService(PaymentType.KAKAO_PAY)).willReturn(paymentService);
            given(paymentService.ready(any())).willReturn(PaymentReadyResponseDTO.builder()
                    .tid("tid-123").redirectUrl("http://redirect.url").build());

            // when
            PaymentSessionResponseDTO response = orderService.openPaymentSession(1L, 100L, sessionRequest());

            // then
            ArgumentCaptor<PaymentReadyRequestDTO> captor = ArgumentCaptor.forClass(PaymentReadyRequestDTO.class);
            verify(paymentService).ready(captor.capture());
            assertThat(captor.getValue().getApprovalUrl())
                    .isEqualTo("http://localhost/orders/success?orderId=100&sessionId=7");
            assertThat(captor.getValue().getTotalAmount()).isEqualTo(20000);

            InOrder inOrder = inOrder(orderTxHandler, paymentService);
            inOrder.verify(orderTxHandler).openPaymentSession(100L, 1L, PaymentType.KAKAO_PAY);
            inOrder.verify(paymentService).ready(any());
            inOrder.verify(orderTxHandler).attachPaymentTid(7L, "tid-123");

            assertThat(response.getSessionId()).isEqualTo(7L);
            assertThat(response.getTid()).isEqualTo("tid-123");
            assertThat(response.getRedirectUrl()).isEqualTo("http://redirect.url");
            assertThat(response.getAmount()).isEqualTo(20000);
        }

        @Test
        @DisplayName("PG 준비가 실패하면 결제 시도만 실패 처리하고 홀드(주문)는 건드리지 않는다")
        void openPaymentSession_ReadyFails_KeepsHold() {
            // given
            Order order = buildOrder(100L, 2);
            Payment payment = buildPayment(order, 7L, PaymentType.KAKAO_PAY, null);

            given(userService.findById(1L)).willReturn(user);
            given(orderTxHandler.openPaymentSession(100L, 1L, PaymentType.KAKAO_PAY)).willReturn(payment);
            given(orderRepository.findByIdWithFetch(100L)).willReturn(Optional.of(order));
            given(paymentServiceFactory.getService(PaymentType.KAKAO_PAY)).willReturn(paymentService);
            given(paymentService.ready(any())).willThrow(new RuntimeException("PG 통신 실패"));

            // when & then
            assertThatThrownBy(() -> orderService.openPaymentSession(1L, 100L, sessionRequest()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("결제 준비 중 오류");

            verify(orderTxHandler).failPaymentSession(7L);
            verify(orderTxHandler, never()).attachPaymentTid(anyLong(), anyString());
            verify(orderTxHandler, never()).expireHold(anyLong());
        }

        @Test
        @DisplayName("결제 세션을 열 수 없는 주문(만료 등)이면 PG를 부르지 않는다")
        void openPaymentSession_Rejected_DoesNotCallPg() {
            // given
            given(userService.findById(1L)).willReturn(user);
            given(orderTxHandler.openPaymentSession(100L, 1L, PaymentType.KAKAO_PAY))
                    .willThrow(new IllegalStateException("결제 기한이 지난 주문입니다."));

            // when & then
            assertThatThrownBy(() -> orderService.openPaymentSession(1L, 100L, sessionRequest()))
                    .isInstanceOf(IllegalStateException.class);

            verify(paymentServiceFactory, never()).getService(any());
        }
    }

    // ===================================================================== ③ 승인 - 락

    @Nested
    @DisplayName("approveOrder() - 락 처리")
    class ApproveOrderLockTest {

        @Test
        @DisplayName("락 획득에 성공하면 승인 로직을 처리하고 락을 푼다")
        void approveOrder_LockAcquired_DelegatesToDoApprove() throws InterruptedException {
            // given
            Long orderId = 1L;
            Order order = buildOrder(orderId, 1);
            Payment payment = buildPayment(order, 7L, PaymentType.KAKAO_PAY, "tid-1");

            OrderApproveDTO dto = new OrderApproveDTO();
            dto.setOrderId(orderId.toString());
            dto.setSessionId(7L);
            dto.setPg_token("pg-token");

            RLock approveLock = stubApproveLock(orderId);
            given(orderRepository.findByIdWithFetch(orderId)).willReturn(Optional.of(order));
            given(orderTxHandler.beginApproval(orderId, 7L, null)).willReturn(payment);
            given(paymentServiceFactory.getService(PaymentType.KAKAO_PAY)).willReturn(paymentService);

            // when
            orderService.approveOrder(dto, 1L);

            // then
            verify(paymentService).approve(any(PaymentApproveRequestDTO.class));
            verify(orderTxHandler).completeOrderPayment(orderId, 7L, 1L);
            verify(approveLock).unlock();
        }

        @Test
        @DisplayName("토스 형식(ORDER_{주문}_{시각})의 주문 ID도 실제 주문 번호로 락을 잡는다")
        void approveOrder_TossOrderId_ParsesRealOrderId() throws InterruptedException {
            // given
            OrderApproveDTO dto = new OrderApproveDTO();
            dto.setOrderId("ORDER_42_1700000000000");

            RLock approveLock = mock(RLock.class);
            given(redissonClient.getLock("ORDER_APPROVE:42")).willReturn(approveLock);
            given(approveLock.tryLock(10, TimeUnit.SECONDS)).willReturn(false);

            // when & then
            assertThatThrownBy(() -> orderService.approveOrder(dto, 1L))
                    .isInstanceOf(IllegalStateException.class);
            verify(redissonClient).getLock("ORDER_APPROVE:42");
        }

        @Test
        @DisplayName("락 획득에 실패하면 IllegalStateException을 던진다")
        void approveOrder_LockNotAcquired_ThrowsIllegalStateException() throws InterruptedException {
            // given
            Long orderId = 1L;
            OrderApproveDTO dto = new OrderApproveDTO();
            dto.setOrderId(orderId.toString());

            RLock approveLock = mock(RLock.class);
            given(redissonClient.getLock("ORDER_APPROVE:" + orderId)).willReturn(approveLock);
            given(approveLock.tryLock(10, TimeUnit.SECONDS)).willReturn(false);

            // when & then
            assertThatThrownBy(() -> orderService.approveOrder(dto, 1L))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("결제 승인이 처리 중");

            verify(orderRepository, never()).findByIdWithFetch(anyLong());
            verify(approveLock, never()).unlock();
        }

        @Test
        @DisplayName("락 대기 중 인터럽트가 발생하면 인터럽트 상태를 복원하고 IllegalStateException을 던진다")
        void approveOrder_InterruptedDuringTryLock_ReInterruptsAndThrows() throws InterruptedException {
            // given
            Long orderId = 1L;
            OrderApproveDTO dto = new OrderApproveDTO();
            dto.setOrderId(orderId.toString());

            RLock approveLock = mock(RLock.class);
            given(redissonClient.getLock("ORDER_APPROVE:" + orderId)).willReturn(approveLock);
            given(approveLock.tryLock(10, TimeUnit.SECONDS)).willThrow(new InterruptedException());

            // when & then
            assertThatThrownBy(() -> orderService.approveOrder(dto, 1L))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(approveLock, never()).unlock();
        }
    }

    // ===================================================================== ③ 승인 - 본문

    @Nested
    @DisplayName("approveOrder() - 승인 처리")
    class DoApproveTest {

        private final Long userId = 1L;
        private final Long orderId = 1L;
        private final Long sessionId = 7L;

        private Order order;
        private Payment payment;

        @BeforeEach
        void setUpApprove() throws InterruptedException {
            order = buildOrder(orderId, 2); // totalAmount = 20000
            payment = buildPayment(order, sessionId, PaymentType.KAKAO_PAY, "tid-1");
            stubApproveLock(orderId);
            given(orderRepository.findByIdWithFetch(orderId)).willReturn(Optional.of(order));
            given(orderTxHandler.beginApproval(eq(orderId), eq(sessionId), any())).willReturn(payment);
            given(paymentServiceFactory.getService(PaymentType.KAKAO_PAY)).willReturn(paymentService);
        }

        private OrderApproveDTO approveDto() {
            OrderApproveDTO dto = new OrderApproveDTO();
            dto.setOrderId(orderId.toString());
            dto.setSessionId(sessionId);
            dto.setPg_token("pg-token-1");
            return dto;
        }

        @Test
        @DisplayName("이미 결제 완료(PAID)된 주문이면 PG 승인 호출 없이 바로 반환한다")
        void alreadyPaid_ShortCircuits() {
            // given
            ReflectionTestUtils.setField(order, "status", OrderStatus.PAID);

            // when
            OrderDetailDTO result = orderService.approveOrder(approveDto(), userId);

            // then
            assertThat(result.getStatus()).isEqualTo(OrderStatus.PAID.name());
            verify(orderTxHandler, never()).beginApproval(anyLong(), anyLong(), any());
            verify(paymentService, never()).approve(any());
        }

        @Test
        @DisplayName("결제 확인 중(APPROVING)인 주문이면 다시 승인하지 않고 현재 상태를 돌려준다 (배치가 확정)")
        void approving_ShortCircuits() {
            // given
            ReflectionTestUtils.setField(order, "status", OrderStatus.APPROVING);

            // when
            OrderDetailDTO result = orderService.approveOrder(approveDto(), userId);

            // then
            assertThat(result.getStatus()).isEqualTo(OrderStatus.APPROVING.name());
            verify(orderTxHandler, never()).beginApproval(anyLong(), anyLong(), any());
            verify(paymentService, never()).approve(any());
        }

        @Test
        @DisplayName("결제 세션 ID가 없으면 승인하지 않는다")
        void missingSessionId_Throws() {
            // given
            OrderApproveDTO dto = approveDto();
            dto.setSessionId(null);

            // when & then
            assertThatThrownBy(() -> orderService.approveOrder(dto, userId))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("결제 세션");
            verify(orderTxHandler, never()).beginApproval(anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("다른 사용자의 주문이면 SecurityException을 던진다")
        void otherUser_Throws() {
            assertThatThrownBy(() -> orderService.approveOrder(approveDto(), 999L))
                    .isInstanceOf(SecurityException.class);
            verify(orderTxHandler, never()).beginApproval(anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("요청 금액이 서버가 계산한 주문 금액과 다르면 IllegalArgumentException을 던진다")
        void amountMismatch_Throws() {
            // given
            OrderApproveDTO dto = approveDto();
            dto.setAmount(999999);

            // when & then
            assertThatThrownBy(() -> orderService.approveOrder(dto, userId))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("결제 금액이 주문 금액과 일치하지 않습니다.");
            verify(orderTxHandler, never()).beginApproval(anyLong(), anyLong(), any());
            verify(paymentService, never()).approve(any());
        }

        @Test
        @DisplayName("APPROVING 커밋(beginApproval) → PG 승인 → 결제 완료 순서로 진행하고, PG 요청엔 결제 시도의 tid·금액을 쓴다")
        void success_BeginsApprovalBeforePg() {
            // given
            OrderApproveDTO dto = approveDto();
            dto.setAmount(20000);

            // when
            orderService.approveOrder(dto, userId);

            // then
            InOrder inOrder = inOrder(orderTxHandler, paymentService);
            inOrder.verify(orderTxHandler).beginApproval(orderId, sessionId, null);
            inOrder.verify(paymentService).approve(any(PaymentApproveRequestDTO.class));
            inOrder.verify(orderTxHandler).completeOrderPayment(orderId, sessionId, userId);

            ArgumentCaptor<PaymentApproveRequestDTO> captor = ArgumentCaptor.forClass(PaymentApproveRequestDTO.class);
            verify(paymentService).approve(captor.capture());
            assertThat(captor.getValue().getTid()).isEqualTo("tid-1");
            assertThat(captor.getValue().getAmount()).isEqualTo(payment.getAmount());
            assertThat(captor.getValue().getPartnerOrderId()).isEqualTo(orderId.toString());
        }

        @Test
        @DisplayName("PG 결제 식별값(네이버 paymentId)을 beginApproval에 넘겨 PG 호출 전에 저장한다")
        void passesPgPaymentKeyToBeginApproval() {
            // given
            OrderApproveDTO dto = approveDto();
            dto.setPg_token(null);
            dto.setPaymentId("naver-payment-1");

            // when
            orderService.approveOrder(dto, userId);

            // then
            verify(orderTxHandler).beginApproval(orderId, sessionId, "naver-payment-1");
        }

        @Test
        @DisplayName("beginApproval에서 거절되면(만료·대체된 결제) PG 승인을 부르지 않는다")
        void beginApprovalRejects_DoesNotCallPg() {
            // given
            given(orderTxHandler.beginApproval(eq(orderId), eq(sessionId), any()))
                    .willThrow(new IllegalStateException("결제 기한이 지난 주문입니다."));

            // when & then
            assertThatThrownBy(() -> orderService.approveOrder(approveDto(), userId))
                    .isInstanceOf(IllegalStateException.class);
            verify(paymentService, never()).approve(any());
        }

        @Test
        @DisplayName("PG가 거절하면 PG 상태를 확인한 뒤 결제 시도를 실패 처리하고 홀드로 되돌린다")
        void declined_FailsApprovalAndThrows() {
            // given
            willThrow(new PaymentDeclinedException("잔액 부족")).given(paymentService).approve(any());
            given(paymentService.inquire(payment)).willReturn(PaymentStatus.NOT_PAID);
            given(orderTxHandler.failApproval(orderId, sessionId)).willReturn(OrderStatus.PAYMENT_PENDING);

            // when & then
            assertThatThrownBy(() -> orderService.approveOrder(approveDto(), userId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("다시 결제해주세요");

            verify(paymentService).inquire(payment);
            verify(orderTxHandler).failApproval(orderId, sessionId);
            verify(orderTxHandler, never()).completeOrderPayment(anyLong(), anyLong(), anyLong());
        }

        @Test
        @DisplayName("PG가 거절했고 그 사이 홀드도 만료됐으면 주문 취소 안내로 예외를 던진다")
        void declined_HoldExpired_ThrowsExpiredMessage() {
            // given
            willThrow(new PaymentDeclinedException("거절")).given(paymentService).approve(any());
            given(paymentService.inquire(payment)).willReturn(PaymentStatus.NOT_PAID);
            given(orderTxHandler.failApproval(orderId, sessionId)).willReturn(OrderStatus.EXPIRED);

            // when & then
            assertThatThrownBy(() -> orderService.approveOrder(approveDto(), userId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("결제 기한도 지나");
        }

        @Test
        @DisplayName("PG가 거절 응답을 줬어도 조회 결과가 결제 완료면 결제 완료로 처리한다")
        void declinedButInquirePaid_Completes() {
            // given
            willThrow(new PaymentDeclinedException("중복 요청")).given(paymentService).approve(any());
            given(paymentService.inquire(payment)).willReturn(PaymentStatus.PAID);
            given(orderTxHandler.completeOrderPayment(orderId, sessionId, userId)).willReturn(true);

            // when
            orderService.approveOrder(approveDto(), userId);

            // then
            verify(orderTxHandler).completeOrderPayment(orderId, sessionId, userId);
            verify(orderTxHandler, never()).failApproval(anyLong(), anyLong());
        }

        @Test
        @DisplayName("PG 응답을 알 수 없으면(타임아웃 등) 되돌리지 않고 APPROVING으로 남겨 배치에 맡긴다")
        void unknownOutcome_LeavesApprovingForBatch() {
            // given
            willThrow(new RuntimeException("Read timed out")).given(paymentService).approve(any());
            ReflectionTestUtils.setField(order, "status", OrderStatus.PAYMENT_PENDING);
            // beginApproval 이후 다시 읽으면 APPROVING
            given(orderTxHandler.beginApproval(eq(orderId), eq(sessionId), any())).willAnswer(inv -> {
                ReflectionTestUtils.setField(order, "status", OrderStatus.APPROVING);
                return payment;
            });

            // when
            OrderDetailDTO result = orderService.approveOrder(approveDto(), userId);

            // then
            assertThat(result.getStatus()).isEqualTo(OrderStatus.APPROVING.name());
            verify(orderTxHandler, never()).failApproval(anyLong(), anyLong());
            verify(orderTxHandler, never()).completeOrderPayment(anyLong(), anyLong(), anyLong());
            verify(paymentService, never()).cancel(anyString(), anyString(), any());
        }

        @Test
        @DisplayName("PG 승인 후 DB 반영이 실패해도 PG 취소(환불)를 하지 않는다 (배치가 다시 반영)")
        void completeFails_DoesNotCancelPg() {
            // given
            willThrow(new RuntimeException("DB 업데이트 실패"))
                    .given(orderTxHandler).completeOrderPayment(orderId, sessionId, userId);

            // when
            orderService.approveOrder(approveDto(), userId);

            // then
            verify(paymentService, never()).cancel(anyString(), anyString(), any());
            verify(orderTxHandler, never()).failApproval(anyLong(), anyLong());
            verify(orderTxHandler, never()).clearOrderedCartItems(anyLong(), anyLong());
        }

        @Test
        @DisplayName("이번 요청으로 결제 완료 처리했으면 장바구니를 정리하고, 정리 실패는 무시한다")
        void completed_ClearsCartQuietly() {
            // given
            given(orderTxHandler.completeOrderPayment(orderId, sessionId, userId)).willReturn(true);
            willThrow(new RuntimeException("장바구니 삭제 실패"))
                    .given(orderTxHandler).clearOrderedCartItems(orderId, userId);

            // when
            orderService.approveOrder(approveDto(), userId);

            // then
            verify(orderTxHandler).clearOrderedCartItems(orderId, userId);
        }

        @Test
        @DisplayName("다른 요청(배치 등)이 이미 결제 완료 처리했으면 장바구니를 다시 정리하지 않는다")
        void alreadyCompletedByOther_DoesNotClearCart() {
            // given
            given(orderTxHandler.completeOrderPayment(orderId, sessionId, userId)).willReturn(false);

            // when
            orderService.approveOrder(approveDto(), userId);

            // then
            verify(orderTxHandler, never()).clearOrderedCartItems(anyLong(), anyLong());
        }
    }
}
