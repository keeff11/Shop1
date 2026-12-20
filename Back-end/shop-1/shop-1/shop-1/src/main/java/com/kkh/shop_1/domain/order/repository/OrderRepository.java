package com.kkh.shop_1.domain.order.repository;

import com.kkh.shop_1.domain.order.entity.Order;
import com.kkh.shop_1.domain.order.entity.OrderItem;
import com.kkh.shop_1.domain.order.entity.OrderStatus;
import com.kkh.shop_1.domain.user.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, Long> {

    @Query("SELECT DISTINCT o FROM Order o " +
            "JOIN FETCH o.orderItems oi " +
            "JOIN FETCH oi.item " +
            "JOIN FETCH o.address " + // ★ 추가됨
            "WHERE o.user = :user " +
            "ORDER BY o.orderDate DESC")
    List<Order> findByUserWithFetch(@Param("user") User user);

    @Query("SELECT DISTINCT o FROM Order o " +
            "JOIN FETCH o.orderItems oi " +
            "JOIN FETCH oi.item " +
            "JOIN FETCH o.address " +
            "WHERE o.id = :orderId")
    Optional<Order> findByIdWithFetch(@Param("orderId") Long orderId);

    List<Order> findByUser(User user);

    @Query("select oi from OrderItem oi where oi.id = :orderItemId")
    Optional<OrderItem> findOrderItemById(@Param("orderItemId") Long orderItemId);

    /**
     * 홀드 만료 배치용: 결제 대기(홀드) 상태로 만료 시각이 지난 주문 id.
     * expires_at이 없는 주문(홀드/결제 세션 분리 전 흐름으로 만든 주문)은 대상에서 뺀다.
     * 그 주문들은 이미 PG 결제창이 열렸던(tid가 있는) 주문이라, PG 확인 없이 만료시키면
     * "돈은 나갔는데 주문은 만료·재고 복구" 어긋남이 생길 수 있다. 수동으로 확인해 정리한다.
     */
    @Query("SELECT o.id FROM Order o WHERE o.status = :status AND o.expiresAt < :now")
    List<Long> findExpiredHoldIds(@Param("status") OrderStatus status,
                                  @Param("now") LocalDateTime now);
}