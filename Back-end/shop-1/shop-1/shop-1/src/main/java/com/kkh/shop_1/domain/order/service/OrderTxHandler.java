package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.cart.service.CartItemService;
import com.kkh.shop_1.domain.coupon.entity.UserCoupon;
import com.kkh.shop_1.domain.coupon.service.CouponService;
import com.kkh.shop_1.domain.item.entity.Item;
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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 *
 * 주문·결제 상태를 바꾸는 짧은 DB 트랜잭션 모음. PG 호출(외부 I/O)은 여기 두지 않고 OrderService가 트랜잭션 밖에서 한다.
 *
 * 주문 상태를 바꾸는 메서드는 모두 주문 행을 잠그고(SELECT ... FOR UPDATE) 최신 상태를 다시 읽은 뒤 전이 조건을 확인한다.
 * 승인 요청·결제 정합성 배치·홀드 만료 배치가 같은 주문을 동시에 건드려도 한쪽만 이기고, 재고 복구 같은 부수 효과는
 * 상태 전이가 실제로 일어났을 때 한 번만 일어난다.
 *
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderTxHandler {

    private final AddressService addressService;
    private final ItemService itemService;
    private final CouponService couponService;
    private final OrderRepository orderRepository;
    private final PaymentRepository paymentRepository;
    private final CartItemService cartItemService;
    private final OutboxEventService outboxEventService;
    private final EntityManager entityManager;

    // ===================================================================== ① 홀드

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
        // user는 이 트랜잭션 밖에서 조회한 엔티티라 지연 로딩 컬렉션(addresses)을 쓸 수 없다. 연관관계는 Address.user로 저장된다.
        addressService.save(newAddress);
        return newAddress;
    }

    /**
     * 주문(재고 홀드) 생성: 재고 조건부 차감, 쿠폰 적용·예약. PG는 부르지 않는다.
     */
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
        Order saved = orderRepository.save(order);

        // 주문 id가 생긴 뒤 쿠폰을 이 주문에 예약한다. 같은 쿠폰을 잡은 다른 주문이 있으면 여기서 실패하고 TX 전체(재고 포함)가 롤백된다.
        for (OrderItem orderItem : saved.getOrderItems()) {
            if (orderItem.getUserCouponId() != null) {
                couponService.reserveUserCoupon(orderItem.getUserCouponId(), saved.getId());
            }
        }
        return saved;
    }

    // ===================================================================== ② 결제 세션

    /**
     * 결제 시도를 만든다(PG 준비 호출 전). 같은 주문의 이전 READY 결제는 버리고, PG 결제창이 열려 있는 동안
     * 홀드가 만료되지 않도록 만료 시각을 늘린다.
     */
    @Transactional
    public Payment openPaymentSession(Long orderId, Long userId, PaymentType paymentType) {
        Order order = lockOrder(orderId);
        validateOwner(order, userId);

        if (order.getStatus() != OrderStatus.PAYMENT_PENDING) {
            throw new IllegalStateException("결제할 수 있는 주문이 아닙니다. (status: " + order.getStatus() + ")");
        }
        LocalDateTime now = LocalDateTime.now();
        if (order.isHoldExpired(now)) {
            throw new IllegalStateException("결제 기한이 지난 주문입니다. 다시 주문해주세요.");
        }

        paymentRepository.findByOrder_IdAndStatus(orderId, PaymentAttemptStatus.READY)
                .forEach(Payment::abandon);

        PaymentType type = paymentType != null ? paymentType : order.getPaymentType();
        order.setPaymentType(type);
        order.extendHoldForPayment(now);

        return paymentRepository.save(Payment.ready(order, type, order.getTotalAmount()));
    }

    @Transactional
    public void attachPaymentTid(Long paymentId, String tid) {
        findPayment(paymentId).attachTid(tid);
    }

    /** PG 준비 실패. 주문(홀드)은 그대로 두므로 다시 결제할 수 있다. */
    @Transactional
    public void failPaymentSession(Long paymentId) {
        Payment payment = findPayment(paymentId);
        if (payment.getStatus() == PaymentAttemptStatus.READY) {
            payment.markReadyFailed();
        }
    }

    // ===================================================================== ③ 승인

    /**
     * PG 승인을 호출하기 "전에" 커밋하는 지점. 주문 APPROVING, 결제 APPROVE_PENDING으로 바꾸고 PG 결제 식별값을 남긴다.
     * 이 커밋 이후에는 홀드 만료 배치가 이 주문을 건드리지 않고, 결과가 어떻든 결제 정합성 배치가 PG에 물어 확정한다.
     *
     * @throws IllegalStateException 홀드가 만료됐거나, 이미 처리됐거나, 새 결제로 대체된 결제 — PG 승인을 부르면 안 된다
     */
    @Transactional
    public Payment beginApproval(Long orderId, Long paymentId, String pgPaymentKey) {
        Order order = lockOrder(orderId);
        Payment payment = findPayment(paymentId);
        if (!payment.belongsTo(orderId)) {
            throw new IllegalArgumentException("주문과 결제 정보가 일치하지 않습니다.");
        }
        if (order.getStatus() != OrderStatus.PAYMENT_PENDING) {
            throw new IllegalStateException("결제 대기 중인 주문이 아닙니다. (status: " + order.getStatus() + ")");
        }
        LocalDateTime now = LocalDateTime.now();
        if (order.isHoldExpired(now)) {
            throw new IllegalStateException("결제 기한이 지난 주문입니다. 다시 주문해주세요.");
        }

        payment.startApproval(pgPaymentKey, now);
        order.startApproval();
        return payment;
    }

    /**
     * PG 승인 확정 반영. 승인 요청과 결제 정합성 배치 양쪽에서 호출되므로 멱등하게 동작한다.
     *
     * @return 이번 호출로 결제 완료 처리했으면 true, 이미 PAID였으면 false
     */
    @Transactional
    public boolean completeOrderPayment(Long orderId, Long paymentId, Long userId) {
        Order order = lockOrder(orderId);

        if (order.getStatus() == OrderStatus.PAID) {
            log.info("이미 결제 완료 처리된 주문입니다. orderId={}", orderId);
            return false;
        }

        Payment payment = findPayment(paymentId);
        payment.approve();          // APPROVE_PENDING 이 아니면 예외
        order.completePayment(payment); // APPROVING 이 아니면 예외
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
     * PG가 승인하지 않았음이 확실할 때. 결제 시도는 FAILED, 주문은 홀드로 되돌린다(다시 결제 가능).
     * 그 사이 홀드 만료 시각이 지났으면 주문을 EXPIRED로 끝내고 재고·쿠폰 예약을 돌려놓는다.
     *
     * @return 처리 후 주문 상태
     */
    @Transactional
    public OrderStatus failApproval(Long orderId, Long paymentId) {
        Order order = lockOrder(orderId);
        Payment payment = findPayment(paymentId);

        if (payment.getStatus() != PaymentAttemptStatus.APPROVE_PENDING || order.getStatus() != OrderStatus.APPROVING) {
            log.warn("승인 대기 상태가 아니라 승인 실패 처리를 건너뜁니다. orderId={}, order={}, payment={}",
                    orderId, order.getStatus(), payment.getStatus());
            return order.getStatus();
        }

        payment.failApproval();
        boolean expired = order.revertApproval(LocalDateTime.now());
        if (expired) {
            releaseHold(order);
        }
        return order.getStatus();
    }

    // ===================================================================== 홀드 만료

    /**
     * 홀드 만료. 결제 대기 상태로 만료 시각이 지난 주문만 EXPIRED로 바꾸고 재고·쿠폰 예약을 돌려놓는다.
     * PG에 묻지 않는다 — 세 PG 모두 가맹점의 승인 호출 없이는 결제가 완료되지 않고, 승인 호출은 반드시
     * APPROVING 전이(beginApproval)를 먼저 커밋한 뒤에 하므로 PAYMENT_PENDING 주문에 돈이 들어왔을 수 없다.
     *
     * @return 이번 호출로 만료 처리했으면 true
     */
    @Transactional
    public boolean expireHold(Long orderId) {
        Order order = lockOrder(orderId);

        if (order.getStatus() != OrderStatus.PAYMENT_PENDING || !order.isHoldExpired(LocalDateTime.now())) {
            log.info("만료 대상이 아니라 건너뜁니다. orderId={}, status={}, expiresAt={}",
                    orderId, order.getStatus(), order.getExpiresAt());
            return false;
        }

        order.expireHold();
        paymentRepository.findByOrder_IdAndStatus(orderId, PaymentAttemptStatus.READY)
                .forEach(Payment::abandon);
        releaseHold(order);
        log.info("▶ [홀드 만료] 주문 {} 재고·쿠폰 예약 반환 완료", orderId);
        return true;
    }

    // ===================================================================== 장바구니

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

    // ===================================================================== private

    private void releaseHold(Order order) {
        for (OrderItem orderItem : order.getOrderItems()) {
            itemService.increaseStock(orderItem.getItem().getId(), orderItem.getQuantity());
            if (orderItem.getUserCouponId() != null) {
                couponService.releaseUserCoupon(orderItem.getUserCouponId(), order.getId());
            }
        }
    }

    /**
     * 주문 행을 SELECT ... FOR UPDATE로 잠그고 최신 상태로 다시 읽는다.
     * findById로 읽은 시점과 잠금을 얻은 시점 사이에 다른 요청이 상태를 바꿨을 수 있어서,
     * refresh(잠금 포함)로 DB의 현재 값을 강제로 다시 읽는다.
     */
    private Order lockOrder(Long orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("해당 주문이 존재하지 않습니다. ID: " + orderId));
        entityManager.refresh(order, LockModeType.PESSIMISTIC_WRITE);
        return order;
    }

    private Payment findPayment(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new IllegalArgumentException("결제 정보를 찾을 수 없습니다. ID: " + paymentId));
        // 주문 행 잠금을 잡은 뒤 읽으므로 최신 값이어야 한다 (영속성 컨텍스트에 남은 값 회피)
        if (entityManager.contains(payment)) {
            entityManager.refresh(payment);
        }
        return payment;
    }

    private void validateOwner(Order order, Long userId) {
        if (!order.getUser().getId().equals(userId)) {
            throw new SecurityException("해당 주문에 대한 권한이 없습니다.");
        }
    }
}
