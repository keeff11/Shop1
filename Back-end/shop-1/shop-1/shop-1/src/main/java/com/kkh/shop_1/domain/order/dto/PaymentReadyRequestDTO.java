package com.kkh.shop_1.domain.order.dto;

import com.kkh.shop_1.domain.order.entity.Order;
import com.kkh.shop_1.domain.order.entity.OrderItem;
import com.kkh.shop_1.domain.order.entity.PaymentType;
import com.kkh.shop_1.domain.user.entity.User;
import lombok.*;

import java.util.List;

@Getter
@Builder(access = AccessLevel.PRIVATE)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentReadyRequestDTO {

    private PaymentType paymentType;
    private String partnerOrderId;
    private String partnerUserId;
    private String itemName;
    private int quantity;
    private int totalAmount;

    private String approvalUrl;
    private String cancelUrl;
    private String failUrl;

    public static PaymentReadyRequestDTO of(User user, Order order, PaymentType paymentType,
                                            String approvalUrl, String cancelUrl, String failUrl) {
        return PaymentReadyRequestDTO.builder()
                .paymentType(paymentType)
                .partnerOrderId(order.getId().toString())
                .partnerUserId(user.getId().toString())
                .itemName(generateItemName(order))
                .quantity(order.getTotalQuantity())
                .totalAmount(order.getTotalAmount())
                .approvalUrl(approvalUrl)
                .cancelUrl(cancelUrl)
                .failUrl(failUrl)
                .build();
    }

    /**
     *
     * 결제창에 표시될 상품명 생성
     *
     */
    public static String generateItemName(Order order) {
        List<OrderItem> items = order.getOrderItems();
        if (items.isEmpty()) {
            return "주문 상품";
        }

        String firstItemName = items.get(0).getItem().getName();
        int otherCount = items.size() - 1;

        return otherCount > 0
                ? String.format("%s 외 %d건", firstItemName, otherCount)
                : firstItemName;
    }
}