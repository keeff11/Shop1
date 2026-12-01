package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.cart.service.CartItemService;
import com.kkh.shop_1.domain.coupon.entity.Coupon;
import com.kkh.shop_1.domain.coupon.entity.DiscountType;
import com.kkh.shop_1.domain.coupon.entity.UserCoupon;
import com.kkh.shop_1.domain.coupon.service.CouponService;
import com.kkh.shop_1.domain.item.entity.Item;
import com.kkh.shop_1.domain.item.entity.ItemCategory;
import com.kkh.shop_1.domain.item.entity.ItemStatus;
import com.kkh.shop_1.domain.item.service.ItemService;
import com.kkh.shop_1.domain.order.dto.OrderPaidEventPayload;
import com.kkh.shop_1.domain.order.dto.OrderRequestDTO;
import com.kkh.shop_1.domain.order.entity.*;
import com.kkh.shop_1.domain.order.repository.OrderRepository;
import com.kkh.shop_1.domain.order.repository.PaymentRepository;
import com.kkh.shop_1.domain.outbox.service.OutboxEventService;
import com.kkh.shop_1.domain.user.entity.Address;
import com.kkh.shop_1.domain.user.entity.User;
import com.kkh.shop_1.domain.user.service.AddressService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderTxHandlerTest {

    @InjectMocks
    private OrderTxHandler orderTxHandler;

    @Mock private AddressService addressService;
    @Mock private ItemService itemService;
    @Mock private CouponService couponService;
    @Mock private OrderRepository orderRepository;
    @Mock private PaymentRepository paymentRepository;
    @Mock private CartItemService cartItemService;
    @Mock private OutboxEventService outboxEventService;
    @Mock private EntityManager entityManager;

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

    private Order buildOrder(Long orderId, int quantity) {
        Order order = Order.create(user, address);
        ReflectionTestUtils.setField(order, "id", orderId);
        order.addOrderItem(OrderItem.create(item, quantity));
        given(orderRepository.findById(orderId)).willReturn(Optional.of(order));
        return order;
    }

    private Order withStatus(Order order, OrderStatus status) {
        ReflectionTestUtils.setField(order, "status", status);
        return order;
    }

    private Order expired(Order order) {
        ReflectionTestUtils.setField(order, "expiresAt", LocalDateTime.now().minusMinutes(1));
        return order;
    }

    private Payment buildPayment(Long paymentId, Order order, PaymentAttemptStatus status) {
        Payment payment = Payment.ready(order, PaymentType.KAKAO_PAY, order.getTotalAmount());
        ReflectionTestUtils.setField(payment, "id", paymentId);
        ReflectionTestUtils.setField(payment, "tid", "tid-" + paymentId);
        ReflectionTestUtils.setField(payment, "status", status);
        given(paymentRepository.findById(paymentId)).willReturn(Optional.of(payment));
        return payment;
    }

    // ================================================================== ① 홀드

    @Nested
    @DisplayName("getOrCreateAddress()")
    class GetOrCreateAddressTest {

        @Test
        @DisplayName("addressId가 있으면 기존 배송지를 조회해서 재사용한다")
        void addressIdProvided_ReusesExistingAddress() {
            OrderRequestDTO dto = OrderRequestDTO.builder().addressId(1L).build();
            given(addressService.findById(1L)).willReturn(Optional.of(address));

            Address result = orderTxHandler.getOrCreateAddress(user, dto);

            assertThat(result).isEqualTo(address);
            verify(addressService, never()).save(any(Address.class));
        }

        @Test
        @DisplayName("addressId가 없으면 새 배송지를 생성하고 저장한다")
        void addressIdMissing_CreatesAndSavesNewAddress() {
            OrderRequestDTO dto = OrderRequestDTO.builder()
                    .zipCode("54321").roadAddress("New Road").detailAddress("202")
                    .recipientName("New Recipient").recipientPhone("010-9876-5432")
                    .build();

            Address result = orderTxHandler.getOrCreateAddress(user, dto);

            assertThat(result.getZipCode()).isEqualTo("54321");
            assertThat(user.getAddresses()).contains(result);
            verify(addressService).save(result);
        }

        @Test
        @DisplayName("addressId가 있지만 존재하지 않으면 예외를 던진다")
        void addressIdProvided_NotFound_ThrowsException() {
            OrderRequestDTO dto = OrderRequestDTO.builder().addressId(999L).build();
            given(addressService.findById(999L)).willReturn(Optional.empty());

            assertThatThrownBy(() -> orderTxHandler.getOrCreateAddress(user, dto))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("배송지 정보를 찾을 수 없습니다.");
        }
    }

    @Nested
    @DisplayName("createOrder() - 홀드")
    class CreateOrderTest {

        private OrderRequestDTO request(Long couponId) {
            return OrderRequestDTO.builder()
                    .paymentType(PaymentType.TOSS_PAY)
                    .itemOrders(Collections.singletonList(OrderRequestDTO.ItemOrder.builder()
                            .itemId(1L).quantity(3).couponId(couponId).build()))
                    .build();
        }

        @Test
        @DisplayName("재고를 차감하고 결제 대기(홀드) 주문을 만들며, 만료 시각을 정한다. PG는 부르지 않는다")
        void createsHeldOrder() {
            given(itemService.findById(1L)).willReturn(Optional.of(item));
            given(orderRepository.save(any(Order.class))).willAnswer(invocation -> {
                Order saved = invocation.getArgument(0);
                ReflectionTestUtils.setField(saved, "id", 100L);
                return saved;
            });

            Order result = orderTxHandler.createOrder(user, address, request(null));

            assertThat(result.getStatus()).isEqualTo(OrderStatus.PAYMENT_PENDING);
            assertThat(result.getPaymentType()).isEqualTo(PaymentType.TOSS_PAY);
            assertThat(result.getExpiresAt()).isAfter(LocalDateTime.now().plusMinutes(14));
            verify(itemService).decreaseStock(1L, 3);
            verify(couponService, never()).reserveUserCoupon(anyLong(), anyLong());
        }

        @Test
        @DisplayName("쿠폰을 적용하고, 저장된 주문 id로 쿠폰을 예약한다")
        void couponProvided_AppliesAndReserves() {
            Coupon coupon = Coupon.builder().id(1L).discountType(DiscountType.FIXED)
                    .discountValue(2000).totalQuantity(10).issuedQuantity(1).build();
            UserCoupon userCoupon = UserCoupon.builder().id(10L).user(user).coupon(coupon).used(false).build();

            given(itemService.findById(1L)).willReturn(Optional.of(item));
            given(couponService.getUsableUserCoupon(user.getId(), 1L)).willReturn(userCoupon);
            given(orderRepository.save(any(Order.class))).willAnswer(invocation -> {
                Order saved = invocation.getArgument(0);
                ReflectionTestUtils.setField(saved, "id", 100L);
                return saved;
            });

            Order result = orderTxHandler.createOrder(user, address, request(1L));

            assertThat(result.getOrderItems().get(0).getUserCouponId()).isEqualTo(10L);
            assertThat(result.getOrderItems().get(0).getFinalPrice()).isEqualTo(8000);
            verify(couponService).reserveUserCoupon(10L, 100L);
        }

        @Test
        @DisplayName("상품을 찾을 수 없으면 예외가 전파되고 주문을 저장하지 않는다")
        void itemNotFound_PropagatesException() {
            given(itemService.findById(1L)).willReturn(Optional.empty());

            assertThatThrownBy(() -> orderTxHandler.createOrder(user, address, request(null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("상품 없음");
            verify(orderRepository, never()).save(any(Order.class));
        }
    }

    // ================================================================== ② 결제 세션

    @Nested
    @DisplayName("openPaymentSession()")
    class OpenPaymentSessionTest {

        @Test
        @DisplayName("주문 행을 잠그고, 이전 READY 결제를 버리고, 서버 금액으로 새 결제 시도를 만든다")
        void createsReadyPayment_AbandoningPrevious() {
            Order order = buildOrder(1L, 2); // 20000
            Payment previous = Payment.ready(order, PaymentType.KAKAO_PAY, 20000);
            given(paymentRepository.findByOrder_IdAndStatus(1L, PaymentAttemptStatus.READY)).willReturn(List.of(previous));
            given(paymentRepository.save(any(Payment.class))).willAnswer(invocation -> invocation.getArgument(0));

            Payment result = orderTxHandler.openPaymentSession(1L, user.getId(), PaymentType.NAVER_PAY);

            verify(entityManager).refresh(order, LockModeType.PESSIMISTIC_WRITE);
            assertThat(previous.getStatus()).isEqualTo(PaymentAttemptStatus.ABANDONED);
            assertThat(result.getStatus()).isEqualTo(PaymentAttemptStatus.READY);
            assertThat(result.getAmount()).isEqualTo(20000);
            assertThat(result.getPaymentType()).isEqualTo(PaymentType.NAVER_PAY);
            assertThat(order.getPaymentType()).isEqualTo(PaymentType.NAVER_PAY);
        }

        @Test
        @DisplayName("결제창이 열려 있는 동안 홀드가 만료되지 않도록 만료 시각을 늘린다")
        void extendsHold() {
            Order order = buildOrder(1L, 1);
            ReflectionTestUtils.setField(order, "expiresAt", LocalDateTime.now().plusMinutes(2));
            given(paymentRepository.save(any(Payment.class))).willAnswer(invocation -> invocation.getArgument(0));

            orderTxHandler.openPaymentSession(1L, user.getId(), PaymentType.KAKAO_PAY);

            assertThat(order.getExpiresAt()).isAfter(LocalDateTime.now().plusMinutes(19));
        }

        @Test
        @DisplayName("홀드가 만료된 주문이면 결제 시도를 만들지 않는다")
        void expiredHold_Throws() {
            expired(buildOrder(1L, 1));

            assertThatThrownBy(() -> orderTxHandler.openPaymentSession(1L, user.getId(), PaymentType.KAKAO_PAY))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("결제 기한");
            verify(paymentRepository, never()).save(any());
        }

        @Test
        @DisplayName("결제 대기 상태가 아니면(승인 중·결제 완료 등) 결제 시도를 만들지 않는다")
        void notPending_Throws() {
            withStatus(buildOrder(1L, 1), OrderStatus.APPROVING);

            assertThatThrownBy(() -> orderTxHandler.openPaymentSession(1L, user.getId(), PaymentType.KAKAO_PAY))
                    .isInstanceOf(IllegalStateException.class);
            verify(paymentRepository, never()).save(any());
        }

        @Test
        @DisplayName("다른 사용자의 주문이면 거절한다")
        void otherUsersOrder_Throws() {
            buildOrder(1L, 1);

            assertThatThrownBy(() -> orderTxHandler.openPaymentSession(1L, 999L, PaymentType.KAKAO_PAY))
                    .isInstanceOf(SecurityException.class);
        }
    }

    @Nested
    @DisplayName("failPaymentSession()")
    class FailPaymentSessionTest {

        @Test
        @DisplayName("PG 준비 실패 시 결제 시도만 FAILED로 바꾸고 주문(홀드)은 건드리지 않는다")
        void marksPaymentFailedOnly() {
            Order order = buildOrder(1L, 1);
            Payment payment = buildPayment(5L, order, PaymentAttemptStatus.READY);

            orderTxHandler.failPaymentSession(5L);

            assertThat(payment.getStatus()).isEqualTo(PaymentAttemptStatus.FAILED);
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PAYMENT_PENDING);
            verify(itemService, never()).increaseStock(anyLong(), anyInt());
        }
    }

    // ================================================================== ③ 승인

    @Nested
    @DisplayName("beginApproval()")
    class BeginApprovalTest {

        @Test
        @DisplayName("주문 APPROVING, 결제 APPROVE_PENDING으로 바꾸고 PG 결제 식별값을 남긴다")
        void startsApproval() {
            Order order = buildOrder(1L, 1);
            Payment payment = buildPayment(5L, order, PaymentAttemptStatus.READY);

            Payment result = orderTxHandler.beginApproval(1L, 5L, "naver-payment-1");

            assertThat(result).isSameAs(payment);
            assertThat(order.getStatus()).isEqualTo(OrderStatus.APPROVING);
            assertThat(payment.getStatus()).isEqualTo(PaymentAttemptStatus.APPROVE_PENDING);
            assertThat(payment.getPgPaymentKey()).isEqualTo("naver-payment-1");
            assertThat(payment.getApproveRequestedAt()).isNotNull();
            verify(entityManager).refresh(order, LockModeType.PESSIMISTIC_WRITE);
        }

        @Test
        @DisplayName("홀드가 만료됐으면 거절해 PG 승인을 막는다")
        void expiredHold_Throws() {
            Order order = expired(buildOrder(1L, 1));
            Payment payment = buildPayment(5L, order, PaymentAttemptStatus.READY);

            assertThatThrownBy(() -> orderTxHandler.beginApproval(1L, 5L, "key"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("결제 기한");
            assertThat(payment.getStatus()).isEqualTo(PaymentAttemptStatus.READY);
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PAYMENT_PENDING);
        }

        @Test
        @DisplayName("새 결제 세션으로 대체된(ABANDONED) 결제면 거절한다")
        void abandonedPayment_Throws() {
            Order order = buildOrder(1L, 1);
            buildPayment(5L, order, PaymentAttemptStatus.ABANDONED);

            assertThatThrownBy(() -> orderTxHandler.beginApproval(1L, 5L, "key"))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PAYMENT_PENDING);
        }

        @Test
        @DisplayName("이미 만료·취소된 주문이면 거절한다")
        void expiredOrder_Throws() {
            Order order = withStatus(buildOrder(1L, 1), OrderStatus.EXPIRED);
            buildPayment(5L, order, PaymentAttemptStatus.READY);

            assertThatThrownBy(() -> orderTxHandler.beginApproval(1L, 5L, "key"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("결제 대기 중인 주문이 아닙니다");
        }

        @Test
        @DisplayName("다른 주문의 결제 시도면 거절한다")
        void paymentOfAnotherOrder_Throws() {
            buildOrder(1L, 1);
            Order other = Order.create(user, address);
            ReflectionTestUtils.setField(other, "id", 2L);
            other.addOrderItem(OrderItem.create(item, 1));
            buildPayment(5L, other, PaymentAttemptStatus.READY);

            assertThatThrownBy(() -> orderTxHandler.beginApproval(1L, 5L, "key"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("completeOrderPayment()")
    class CompleteOrderPaymentTest {

        @Test
        @DisplayName("결제 APPROVED, 주문 PAID로 바꾸고 Outbox·쿠폰 사용을 같은 TX에서 처리한다")
        void completes() {
            Order order = withStatus(buildOrder(1L, 2), OrderStatus.APPROVING);
            Payment payment = buildPayment(5L, order, PaymentAttemptStatus.APPROVE_PENDING);
            Coupon coupon = Coupon.builder().id(1L).discountType(DiscountType.FIXED).discountValue(1000).build();
            order.getOrderItems().get(0).applyCoupon(coupon, 55L);

            boolean result = orderTxHandler.completeOrderPayment(1L, 5L, user.getId());

            assertThat(result).isTrue();
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(order.getTid()).isEqualTo("tid-5");
            assertThat(payment.getStatus()).isEqualTo(PaymentAttemptStatus.APPROVED);
            verify(couponService).markUserCouponUsed(55L);

            ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
            verify(outboxEventService).record(eq("ORDER_PAID"), payloadCaptor.capture());
            OrderPaidEventPayload payload = (OrderPaidEventPayload) payloadCaptor.getValue();
            assertThat(payload.getOrderId()).isEqualTo(1L);
            assertThat(payload.getTotalAmount()).isEqualTo(order.getTotalAmount());
        }

        @Test
        @DisplayName("이미 PAID면(배치가 먼저 확정) 아무것도 하지 않고 false")
        void alreadyPaid_NoOp() {
            withStatus(buildOrder(1L, 1), OrderStatus.PAID);

            assertThat(orderTxHandler.completeOrderPayment(1L, 5L, user.getId())).isFalse();
            verify(outboxEventService, never()).record(any(), any());
            verify(paymentRepository, never()).findById(anyLong());
        }

        @Test
        @DisplayName("승인 중이 아닌 주문이면 예외를 던진다")
        void notApproving_Throws() {
            Order order = buildOrder(1L, 1); // PAYMENT_PENDING
            buildPayment(5L, order, PaymentAttemptStatus.APPROVE_PENDING);

            assertThatThrownBy(() -> orderTxHandler.completeOrderPayment(1L, 5L, user.getId()))
                    .isInstanceOf(IllegalStateException.class);
            verify(outboxEventService, never()).record(any(), any());
        }

        @Test
        @DisplayName("결제 완료 트랜잭션 안에서는 장바구니를 건드리지 않는다")
        void doesNotTouchCart() {
            Order order = withStatus(buildOrder(1L, 1), OrderStatus.APPROVING);
            buildPayment(5L, order, PaymentAttemptStatus.APPROVE_PENDING);

            orderTxHandler.completeOrderPayment(1L, 5L, user.getId());

            verify(cartItemService, never()).deleteCartItemsByUserIdAndItemIds(anyLong(), any());
        }
    }

    @Nested
    @DisplayName("failApproval()")
    class FailApprovalTest {

        @Test
        @DisplayName("홀드가 남아 있으면 주문을 결제 대기로 되돌린다 (재고 유지 → 다시 결제 가능)")
        void revertsToHold() {
            Order order = withStatus(buildOrder(1L, 3), OrderStatus.APPROVING);
            Payment payment = buildPayment(5L, order, PaymentAttemptStatus.APPROVE_PENDING);

            OrderStatus after = orderTxHandler.failApproval(1L, 5L);

            assertThat(after).isEqualTo(OrderStatus.PAYMENT_PENDING);
            assertThat(payment.getStatus()).isEqualTo(PaymentAttemptStatus.FAILED);
            verify(itemService, never()).increaseStock(anyLong(), anyInt());
        }

        @Test
        @DisplayName("그 사이 홀드가 만료됐으면 EXPIRED로 끝내고 재고·쿠폰 예약을 돌려놓는다")
        void expiredMeanwhile_ReleasesHold() {
            Order order = expired(withStatus(buildOrder(1L, 3), OrderStatus.APPROVING));
            Coupon coupon = Coupon.builder().id(1L).discountType(DiscountType.FIXED).discountValue(1000).build();
            order.getOrderItems().get(0).applyCoupon(coupon, 55L);
            buildPayment(5L, order, PaymentAttemptStatus.APPROVE_PENDING);

            OrderStatus after = orderTxHandler.failApproval(1L, 5L);

            assertThat(after).isEqualTo(OrderStatus.EXPIRED);
            verify(itemService).increaseStock(1L, 3);
            verify(couponService).releaseUserCoupon(55L, 1L);
        }

        @Test
        @DisplayName("이미 확정된 결제(APPROVED)면 건드리지 않는다")
        void alreadyApproved_NoOp() {
            Order order = withStatus(buildOrder(1L, 1), OrderStatus.PAID);
            Payment payment = buildPayment(5L, order, PaymentAttemptStatus.APPROVED);

            OrderStatus after = orderTxHandler.failApproval(1L, 5L);

            assertThat(after).isEqualTo(OrderStatus.PAID);
            assertThat(payment.getStatus()).isEqualTo(PaymentAttemptStatus.APPROVED);
        }
    }

    // ================================================================== 홀드 만료

    @Nested
    @DisplayName("expireHold()")
    class ExpireHoldTest {

        @Test
        @DisplayName("만료 시각이 지난 결제 대기 주문을 EXPIRED로 바꾸고 재고·쿠폰·READY 결제를 정리한다")
        void expires() {
            Order order = expired(buildOrder(1L, 3));
            Coupon coupon = Coupon.builder().id(1L).discountType(DiscountType.FIXED).discountValue(1000).build();
            order.getOrderItems().get(0).applyCoupon(coupon, 55L);
            Payment ready = Payment.ready(order, PaymentType.TOSS_PAY, 30000);
            given(paymentRepository.findByOrder_IdAndStatus(1L, PaymentAttemptStatus.READY)).willReturn(List.of(ready));

            boolean result = orderTxHandler.expireHold(1L);

            assertThat(result).isTrue();
            assertThat(order.getStatus()).isEqualTo(OrderStatus.EXPIRED);
            assertThat(ready.getStatus()).isEqualTo(PaymentAttemptStatus.ABANDONED);
            verify(itemService).increaseStock(1L, 3);
            verify(couponService).releaseUserCoupon(55L, 1L);
        }

        @Test
        @DisplayName("승인 중(APPROVING) 주문은 만료시키지 않는다 — 결제 정합성 배치 몫")
        void approving_Skips() {
            expired(withStatus(buildOrder(1L, 3), OrderStatus.APPROVING));

            assertThat(orderTxHandler.expireHold(1L)).isFalse();
            verify(itemService, never()).increaseStock(anyLong(), anyInt());
        }

        @Test
        @DisplayName("잠금 후 다시 보니 만료 시각이 늘어나 있으면(결제 세션을 막 열었음) 건너뛴다")
        void extendedMeanwhile_Skips() {
            buildOrder(1L, 3); // 만료 시각 = 지금 + 15분

            assertThat(orderTxHandler.expireHold(1L)).isFalse();
            verify(itemService, never()).increaseStock(anyLong(), anyInt());
        }

        @Test
        @DisplayName("이미 만료된 주문을 다시 만료시키지 않는다 (재고 이중 복구 방지)")
        void alreadyExpired_Skips() {
            expired(withStatus(buildOrder(1L, 3), OrderStatus.EXPIRED));

            assertThat(orderTxHandler.expireHold(1L)).isFalse();
            verify(itemService, never()).increaseStock(anyLong(), anyInt());
        }
    }

    @Nested
    @DisplayName("clearOrderedCartItems()")
    class ClearOrderedCartItemsTest {

        @Test
        @DisplayName("결제 완료된 주문 상품의 장바구니 항목을 정리한다")
        void cleansUpCartItems() {
            Order order = buildOrder(1L, 1);
            given(orderRepository.findByIdWithFetch(1L)).willReturn(Optional.of(order));

            orderTxHandler.clearOrderedCartItems(1L, user.getId());

            verify(cartItemService).deleteCartItemsByUserIdAndItemIds(eq(user.getId()), eq(List.of(item.getId())));
        }

        @Test
        @DisplayName("장바구니 삭제 실패는 호출부로 전파된다 (호출부가 잡아서 로그만 남긴다)")
        void failurePropagates() {
            Order order = buildOrder(1L, 1);
            given(orderRepository.findByIdWithFetch(1L)).willReturn(Optional.of(order));
            willThrow(new RuntimeException("삭제 실패"))
                    .given(cartItemService).deleteCartItemsByUserIdAndItemIds(anyLong(), any());

            assertThatThrownBy(() -> orderTxHandler.clearOrderedCartItems(1L, user.getId()))
                    .isInstanceOf(RuntimeException.class);
        }
    }
}
