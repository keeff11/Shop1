package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.common.annotation.Idempotent;
import com.kkh.shop_1.domain.order.dto.*;
import com.kkh.shop_1.domain.order.entity.Order;
import com.kkh.shop_1.domain.order.entity.OrderItem;
import com.kkh.shop_1.domain.order.entity.OrderStatus;
import com.kkh.shop_1.domain.order.entity.Payment;
import com.kkh.shop_1.domain.order.repository.OrderRepository;
import com.kkh.shop_1.domain.user.entity.Address;
import com.kkh.shop_1.domain.user.entity.User;
import com.kkh.shop_1.domain.user.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 *
 * 주문 결제 흐름. 세 단계가 각각 별도 요청이다.
 *
 *   ① 홀드      POST /orders/create              재고 차감·쿠폰 예약·주문(PAYMENT_PENDING) 생성. PG 호출 없음.
 *   ② 결제 세션  POST /orders/{orderId}/payments   결제 시도(Payment) 생성 → PG 준비. 실패해도 홀드는 남아 다시 시도할 수 있다.
 *   ③ 승인      GET  /orders/payment/approve      APPROVING 커밋 → PG 승인 → PAID 커밋.
 *
 * PG 호출은 모두 트랜잭션 밖에서 하고, DB 반영은 OrderTxHandler의 짧은 트랜잭션으로 한다.
 *
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    private final UserService userService;
    private final OrderRepository orderRepository;
    private final PaymentServiceFactory paymentServiceFactory;
    private final OrderTxHandler orderTxHandler;

    private final RedissonClient redissonClient;

    // ===================================================================== ① 홀드

    public OrderResponseDTO holdOrder(Long userId, OrderRequestDTO dto) {

        User user = userService.findById(userId);

        List<Long> sortedItemIds = dto.getItemOrders().stream()
                .map(OrderRequestDTO.ItemOrder::getItemId)
                .distinct()
                .sorted()
                .toList();

        List<RLock> locks = sortedItemIds.stream()
                .map(id -> redissonClient.getLock("ITEM_LOCK:" + id))
                .toList();
        RLock multiLock = redissonClient.getMultiLock(locks.toArray(new RLock[0]));

        Address address;
        Order order;
        boolean isLocked = false;

        try {
            isLocked = multiLock.tryLock(10, 5, TimeUnit.SECONDS);
            if (!isLocked) {
                log.warn("Redis MultiLock 획득 실패 (userId: {})", userId);
                throw new IllegalStateException("현재 요청이 많아 처리가 지연되고 있습니다. 잠시 후 다시 시도해주세요.");
            }

            address = orderTxHandler.getOrCreateAddress(user, dto);
            order = orderTxHandler.createOrder(user, address, dto);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("주문 처리 중 오류가 발생했습니다.");
        } finally {
            if (isLocked) {
                multiLock.unlock();
            }
        }

        return OrderResponseDTO.of(order, address);
    }

    // ===================================================================== ② 결제 세션

    public PaymentSessionResponseDTO openPaymentSession(Long userId, Long orderId, PaymentSessionRequestDTO dto) {
        User user = userService.findById(userId);

        // DB: 결제 시도 생성 (이전 READY 시도는 버리고, 홀드 만료 시각을 결제창 시간만큼 늘린다)
        Payment payment = orderTxHandler.openPaymentSession(orderId, userId, dto.getPaymentType());
        Order order = fetchOrder(orderId);

        String approvalUrl = dto.getApprovalUrl() == null ? null : dto.getApprovalUrl()
                .replace("{orderId}", orderId.toString())
                .replace("{sessionId}", payment.getId().toString());

        // 외부: PG 준비 (트랜잭션 밖)
        PaymentService paymentService = paymentServiceFactory.getService(payment.getPaymentType());
        PaymentReadyResponseDTO ready;
        try {
            ready = paymentService.ready(PaymentReadyRequestDTO.of(
                    user, order, payment.getPaymentType(), approvalUrl, dto.getCancelUrl(), dto.getFailUrl()));
        } catch (Exception e) {
            // 홀드는 그대로 둔다. 결제 시도만 실패로 남기고, 사용자는 결제 세션을 다시 열 수 있다.
            log.error("결제 준비 실패. 홀드는 유지합니다. orderId: {}, paymentId: {}", orderId, payment.getId(), e);
            orderTxHandler.failPaymentSession(payment.getId());
            throw new IllegalStateException("결제 준비 중 오류가 발생했습니다. 잠시 후 다시 시도해주세요.", e);
        }

        // DB: PG 거래 ID 연결
        orderTxHandler.attachPaymentTid(payment.getId(), ready.getTid());

        return PaymentSessionResponseDTO.builder()
                .orderId(orderId)
                .sessionId(payment.getId())
                .paymentType(payment.getPaymentType())
                .tid(ready.getTid())
                .redirectUrl(ready.getRedirectUrl())
                .amount(payment.getAmount())
                .orderName(PaymentReadyRequestDTO.generateItemName(order))
                .expiresAt(order.getExpiresAt())
                .build();
    }

    // ===================================================================== ③ 승인

    @Idempotent(ttlHours = 24)
    public OrderDetailDTO approveOrder(OrderApproveDTO dto, Long userId) {
        Long realOrderId;
        try {
            String rawId = dto.getOrderId();
            if (rawId.startsWith("ORDER_")) {
                String[] parts = rawId.split("_");
                realOrderId = Long.parseLong(parts[1]);
            } else {
                realOrderId = Long.parseLong(rawId);
            }
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
            throw new IllegalArgumentException("잘못된 주문 ID 형식입니다: " + dto.getOrderId());
        }

        // 동일 주문에 대한 결제 승인 요청이 동시에 들어와도(더블클릭, PG 콜백 재시도 등)
        // 하나씩 순차 처리되도록 주문 단위 락을 건다. leaseTime을 지정하지 않아
        // PG 승인 호출이 오래 걸려도 Redisson watchdog이 락을 자동 연장한다.
        // 결제 정합성 배치도 같은 락을 잡아, 승인이 진행 중인 결제는 건드리지 않는다.
        RLock approveLock = redissonClient.getLock("ORDER_APPROVE:" + realOrderId);
        boolean isLocked = false;
        try {
            isLocked = approveLock.tryLock(10, TimeUnit.SECONDS);
            if (!isLocked) {
                throw new IllegalStateException("이미 해당 주문의 결제 승인이 처리 중입니다. 잠시 후 다시 시도해주세요.");
            }
            return doApprove(realOrderId, dto, userId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("결제 승인 처리 중 오류가 발생했습니다.");
        } finally {
            if (isLocked) {
                approveLock.unlock();
            }
        }
    }

    private OrderDetailDTO doApprove(Long orderId, OrderApproveDTO dto, Long userId) {
        Order order = fetchOrder(orderId);
        validateOrderOwner(order, userId);

        if (order.getStatus() == OrderStatus.PAID || order.getStatus() == OrderStatus.APPROVING) {
            // 이미 끝났거나, 이전 요청이 승인 결과를 확정하지 못해 배치가 확정할 차례인 주문
            log.info("이미 결제 완료됐거나 결제 확인 중인 주문입니다. orderId: {}, status: {}", orderId, order.getStatus());
            return OrderDetailDTO.from(order);
        }

        if (dto.getSessionId() == null) {
            throw new IllegalArgumentException("결제 세션 정보가 없습니다. 다시 결제해주세요.");
        }

        // 결제 금액은 클라이언트 값을 신뢰하지 않고 서버가 계산한 주문 총액을 기준으로 검증/사용한다.
        int totalAmount = order.getTotalAmount();
        if (dto.getAmount() != null && dto.getAmount() != totalAmount) {
            log.warn("결제 금액 불일치. orderId: {}, 요청 금액: {}, 주문 금액: {}", orderId, dto.getAmount(), totalAmount);
            throw new IllegalArgumentException("결제 금액이 주문 금액과 일치하지 않습니다.");
        }

        // DB (돌이킬 수 없는 지점): 주문 APPROVING · 결제 APPROVE_PENDING · PG 결제 식별값을 PG 호출 "전에" 커밋한다.
        // 홀드가 만료됐거나 새 결제로 대체된 결제라면 여기서 거절되어 PG 승인을 부르지 않는다(돈이 나가지 않는다).
        Payment payment = orderTxHandler.beginApproval(orderId, dto.getSessionId(), resolvePgPaymentKey(dto));

        PaymentApproveRequestDTO approveRequest = PaymentApproveRequestDTO.builder()
                .paymentType(payment.getPaymentType())
                .tid(payment.getTid())
                .partnerOrderId(orderId.toString())
                .partnerUserId(userId.toString())
                .pgToken(dto.getPg_token())
                .paymentKey(dto.getPaymentKey())
                .paymentId(dto.getPaymentId())
                .amount(payment.getAmount())
                .build();

        // 외부: PG 승인 (트랜잭션 밖)
        PaymentService paymentService = paymentServiceFactory.getService(payment.getPaymentType());
        try {
            paymentService.approve(approveRequest);
        } catch (PaymentDeclinedException e) {
            return handleDeclined(orderId, payment, paymentService, userId, e);
        } catch (Exception e) {
            // 타임아웃 등: PG에서 승인됐는지 알 수 없다. 되돌리지도 취소하지도 않고 APPROVING으로 남겨
            // 결제 정합성 배치가 PG에 물어 확정하게 한다.
            log.error("PG 승인 결과를 알 수 없어 결제 정합성 배치에 맡깁니다. orderId: {}, paymentId: {}", orderId, payment.getId(), e);
            return currentDetail(orderId);
        }

        finalizeApproved(orderId, payment.getId(), userId);
        return currentDetail(orderId);
    }

    /**
     * PG가 거절했다고 답한 경우. 거절 응답이 실제 상태와 다를 가능성(중복 요청 등)에 대비해 PG 상태를 한 번 확인하고,
     * 결제된 것으로 확인될 때만 결제 완료로 처리한다. 그 외에는 결제 시도를 실패로 끝내고 홀드로 되돌린다.
     */
    private OrderDetailDTO handleDeclined(Long orderId, Payment payment, PaymentService paymentService,
                                          Long userId, PaymentDeclinedException declined) {
        PaymentStatus pgStatus = safeInquire(paymentService, payment);
        if (pgStatus == PaymentStatus.PAID) {
            log.warn("PG 거절 응답을 받았지만 조회 결과 결제 완료 상태라 결제 완료로 처리합니다. orderId: {}", orderId);
            finalizeApproved(orderId, payment.getId(), userId);
            return currentDetail(orderId);
        }

        log.warn("PG가 결제를 승인하지 않았습니다. 홀드로 되돌립니다. orderId: {}, paymentId: {}, reason: {}",
                orderId, payment.getId(), declined.getMessage());
        OrderStatus after = orderTxHandler.failApproval(orderId, payment.getId());
        if (after == OrderStatus.EXPIRED) {
            throw new IllegalStateException("결제가 승인되지 않았고 결제 기한도 지나 주문이 취소되었습니다. 다시 주문해주세요.");
        }
        throw new IllegalStateException("결제가 승인되지 않았습니다. 다시 결제해주세요.");
    }

    /**
     * PG 승인 확정을 DB에 반영한다. 실패해도 PG 취소(환불)를 하지 않는다 — 결제는 APPROVE_PENDING으로 남아 있고
     * 결제 정합성 배치가 PG=결제완료를 확인해 다시 반영한다. (즉시 취소는 "주문은 PAID, 돈은 환불" 같은 어긋남을 만든다)
     */
    private void finalizeApproved(Long orderId, Long paymentId, Long userId) {
        boolean completedNow;
        try {
            completedNow = orderTxHandler.completeOrderPayment(orderId, paymentId, userId);
        } catch (Exception e) {
            log.error("PG 승인은 됐지만 DB 반영에 실패했습니다. 결제 정합성 배치가 다시 반영합니다. orderId: {}, paymentId: {}",
                    orderId, paymentId, e);
            return;
        }
        if (completedNow) {
            clearCartQuietly(orderId, userId);
        }
    }

    // ===================================================================== 조회

    @Transactional(readOnly = true)
    public Optional<OrderItem> findByOrderItemId(Long orderItemId) {
        return orderRepository.findOrderItemById(orderItemId);
    }

    @Transactional(readOnly = true)
    public OrderDetailDTO getOrder(Long userId, Long orderId) {
        Order order = fetchOrder(orderId);
        validateOrderOwner(order, userId);
        return OrderDetailDTO.from(order);
    }

    @Transactional(readOnly = true)
    public List<OrderDetailDTO> getOrders(Long userId) {
        User user = userService.findById(userId);
        return orderRepository.findByUserWithFetch(user).stream()
                .map(OrderDetailDTO::from)
                .toList();
    }

    // ===================================================================== private

    /** 네이버는 paymentId, 토스는 paymentKey. 카카오는 준비 단계의 tid로 조회하므로 따로 저장할 값이 없다. */
    private String resolvePgPaymentKey(OrderApproveDTO dto) {
        if (dto.getPaymentId() != null && !dto.getPaymentId().isBlank()) {
            return dto.getPaymentId();
        }
        return dto.getPaymentKey();
    }

    private PaymentStatus safeInquire(PaymentService paymentService, Payment payment) {
        try {
            return paymentService.inquire(payment);
        } catch (Exception e) {
            log.error("PG 결제 상태 조회 실패. paymentId: {}", payment.getId(), e);
            return PaymentStatus.UNKNOWN;
        }
    }

    private void clearCartQuietly(Long orderId, Long userId) {
        try {
            orderTxHandler.clearOrderedCartItems(orderId, userId);
        } catch (Exception e) {
            log.error("장바구니 정리 실패 (결제는 완료됨). orderId: {}", orderId, e);
        }
    }

    private OrderDetailDTO currentDetail(Long orderId) {
        return OrderDetailDTO.from(fetchOrder(orderId));
    }

    private Order fetchOrder(Long orderId) {
        return orderRepository.findByIdWithFetch(orderId)
                .orElseThrow(() -> new IllegalArgumentException("해당 주문이 존재하지 않습니다. ID: " + orderId));
    }

    private void validateOrderOwner(Order order, Long userId) {
        if (!order.getUser().getId().equals(userId)) {
            throw new SecurityException("해당 주문에 대한 열람 권한이 없습니다.");
        }
    }
}
