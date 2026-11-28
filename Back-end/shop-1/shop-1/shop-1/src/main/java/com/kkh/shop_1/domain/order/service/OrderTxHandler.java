package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.cart.service.CartItemService;
import com.kkh.shop_1.domain.coupon.entity.UserCoupon;
import com.kkh.shop_1.domain.coupon.service.CouponService;
import com.kkh.shop_1.domain.item.entity.Item;
import com.kkh.shop_1.domain.item.service.ItemService;
import com.kkh.shop_1.domain.order.dto.OrderPaidEventPayload;
import com.kkh.shop_1.domain.order.dto.OrderRequestDTO;
import com.kkh.shop_1.domain.order.entity.Order;
import com.kkh.shop_1.domain.order.entity.OrderItem;
import com.kkh.shop_1.domain.order.entity.OrderStatus;
import com.kkh.shop_1.domain.order.repository.OrderRepository;
import com.kkh.shop_1.domain.outbox.service.OutboxEventService;
import com.kkh.shop_1.domain.user.entity.Address;
import com.kkh.shop_1.domain.user.entity.User;
import com.kkh.shop_1.domain.user.service.AddressService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class OrderTxHandler {

    private final AddressService addressService;
    private final ItemService itemService;
    private final CouponService couponService;
    private final OrderRepository orderRepository;
    private final CartItemService cartItemService;
    private final OutboxEventService outboxEventService;
    private final EntityManager entityManager;

    @Transactional
    public Address getOrCreateAddress(User user, OrderRequestDTO dto) {
        if (dto.getAddressId() != null) {
            return addressService.findById(dto.getAddressId())
                    .orElseThrow(() -> new IllegalArgumentException("배송지 정보를 찾을 수 없습니다."));
        }
        Address newAddress = Address.create(
                user,
                dto.getZipCode(),
                dto.getRoadAddress(),
                dto.getDetailAddress(),
                dto.getRecipientName(),
                dto.getRecipientPhone()
        );
        addressService.save(newAddress);
        user.addAddress(newAddress);
        return newAddress;
    }

    @Transactional
    public Order createOrder(User user, Address address, OrderRequestDTO dto) {
        Order order = Order.create(user, address);
        order.setPaymentType(dto.getPaymentType());

        for (OrderRequestDTO.ItemOrder io : dto.getItemOrders()) {
            itemService.decreaseStock(io.getItemId(), io.getQuantity());

            Item item = itemService.findById(io.getItemId())
                    .orElseThrow(() -> new IllegalArgumentException("상품 없음 ID: " + io.getItemId()));

            OrderItem orderItem = OrderItem.create(item, io.getQuantity());

            if (io.getCouponId() != null) {
                UserCoupon userCoupon = couponService.getUsableUserCoupon(user.getId(), io.getCouponId());
                orderItem.applyCoupon(userCoupon.getCoupon(), userCoupon.getId());
            }
            order.addOrderItem(orderItem);
        }
        return orderRepository.save(order);
    }

    @Transactional
    public void updateTid(Long orderId, String tid) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("해당 주문이 존재하지 않습니다. ID: " + orderId));
        order.updateTid(tid);
    }

    /**
     * PG 승인을 호출하기 직전, 주문이 아직 결제 대기 상태인지 행 잠금으로 확인하고 PG 결제 식별값을 남긴다.
     * 여기서 커밋된 값이 있어야 승인 직후 장애가 나도 정합성 배치가 PG 상태를 올바른 키로 조회할 수 있다.
     *
     * @throws IllegalStateException 결제 대기 상태가 아닌 주문(배치가 이미 취소한 주문 등) — PG 승인을 부르면 안 된다.
     */
    @Transactional
    public void recordPgPaymentKey(Long orderId, String pgPaymentKey) {
        Order order = lockOrder(orderId);
        if (order.getStatus() != OrderStatus.PAYMENT_PENDING) {
            throw new IllegalStateException("결제 대기 중인 주문이 아닙니다. 다시 주문해주세요. (status: " + order.getStatus() + ")");
        }
        order.recordPgPaymentKey(pgPaymentKey);
    }

    /**
     * 결제 완료 처리. 승인 경로와 정합성 배치 양쪽에서 호출되므로 멱등하게 동작한다.
     *
     * @return 이번 호출로 결제 완료 처리했으면 true, 이미 PAID였으면 false
     * @throws IllegalStateException PAYMENT_PENDING도 PAID도 아닌 주문(이미 취소된 주문 등)
     */
    @Transactional
    public boolean completeOrderPayment(Long orderId, Long userId) {
        Order order = lockOrder(orderId);

        if (order.getStatus() == OrderStatus.PAID) {
            log.info("이미 결제 완료 처리된 주문입니다. orderId={}", orderId);
            return false;
        }

        order.completePayment(order.getTid());
        orderRepository.saveAndFlush(order);

        outboxEventService.record("ORDER_PAID", OrderPaidEventPayload.builder()
                .orderId(order.getId())
                .userId(userId)
                .totalAmount(order.getTotalAmount())
                .paidAt(LocalDateTime.now())
                .build());

        for (OrderItem orderItem : order.getOrderItems()) {
            if (orderItem.getUserCouponId() != null) {
                couponService.markUserCouponUsed(orderItem.getUserCouponId());
            }
        }
        return true;
    }

    /**
     * 결제 완료된 주문 상품을 장바구니에서 정리한다. 결제 완료 트랜잭션이 커밋된 "뒤에" 별도 트랜잭션으로 호출한다.
     * 결제 완료 트랜잭션 안에서 호출하면, 여기서 난 예외를 잡아도 공유 트랜잭션이 rollback-only로 표시되어
     * 결제 완료까지 롤백된다. 호출부는 예외를 잡아 로그만 남긴다.
     */
    @Transactional
    public void clearOrderedCartItems(Long orderId, Long userId) {
        Order order = orderRepository.findByIdWithFetch(orderId)
                .orElseThrow(() -> new IllegalArgumentException("해당 주문이 존재하지 않습니다. ID: " + orderId));

        List<Long> orderedItemIds = order.getOrderItems().stream()
                .map(orderItem -> orderItem.getItem().getId())
                .toList();

        if (!orderedItemIds.isEmpty()) {
            cartItemService.deleteCartItemsByUserIdAndItemIds(userId, orderedItemIds);
        }
    }

    /**
     * 결제 실패/미결제 주문 취소와 재고 복구. 이미 결제 대기 상태가 아니면(다른 쪽이 먼저 완료/취소함) 아무것도 하지 않는다.
     * 재고 복구는 이 상태 전이가 실제로 일어났을 때 한 번만 해야 한다.
     */
    @Transactional
    public void cancelOrderPayment(Long orderId) {
        Order order = lockOrder(orderId);

        if (order.getStatus() != OrderStatus.PAYMENT_PENDING) {
            log.warn("결제 대기 상태가 아니라 취소/재고 복구를 건너뜁니다. orderId={}, status={}", orderId, order.getStatus());
            return;
        }

        order.failPayment();

        for (OrderItem orderItem : order.getOrderItems()) {
            itemService.increaseStock(orderItem.getItem().getId(), orderItem.getQuantity());
        }

        orderRepository.save(order);
        log.info("▶ [내부 DB 취소 처리] 주문 번호 {}에 대한 상태 변경 및 재고 복구 완료", orderId);
    }

    /**
     * 주문 행을 SELECT ... FOR UPDATE로 잠그고 최신 상태로 다시 읽는다.
     * 승인 경로와 정합성 배치가 같은 주문을 동시에 PENDING으로 읽고 각자 덮어쓰는 것(lost update, 재고 이중 복구)을 막는다.
     * open-in-view 때문에 같은 요청에서 이미 읽은 주문이 영속성 컨텍스트에 남아 있을 수 있어서,
     * 조회 쿼리 대신 refresh(잠금 포함)로 DB의 현재 값을 강제로 다시 읽는다.
     */
    private Order lockOrder(Long orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("해당 주문이 존재하지 않습니다. ID: " + orderId));
        entityManager.refresh(order, LockModeType.PESSIMISTIC_WRITE);
        return order;
    }
}