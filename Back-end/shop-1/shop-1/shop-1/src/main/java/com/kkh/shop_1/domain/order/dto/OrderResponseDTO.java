package com.kkh.shop_1.domain.order.dto;

import com.kkh.shop_1.domain.order.entity.Order;
import com.kkh.shop_1.domain.order.entity.PaymentType;
import com.kkh.shop_1.domain.user.entity.Address;
import lombok.*;

import java.time.LocalDateTime;

/**
 * 주문(재고 홀드) 생성 응답. PG 결제창 정보는 결제 세션 응답(PaymentSessionResponseDTO)에 있다.
 */
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OrderResponseDTO {

    private Long orderId;
    private String status;
    private LocalDateTime orderDate;
    // 이 시각까지 결제를 시작하지 않으면 홀드가 풀리고 재고가 돌아간다.
    private LocalDateTime expiresAt;
    private PaymentType paymentType;
    // 서버가 계산한 실제 결제 금액
    private Integer totalAmount;

    // ===== 배송지 정보 =====
    private Long addressId;
    private String zipCode;
    private String roadAddress;
    private String detailAddress;
    private String recipientName;
    private String recipientPhone;

    public static OrderResponseDTO of(Order order, Address address) {
        return OrderResponseDTO.builder()
                .orderId(order.getId())
                .status(order.getStatus().name())
                .orderDate(order.getOrderDate())
                .expiresAt(order.getExpiresAt())
                .paymentType(order.getPaymentType())
                .totalAmount(order.getTotalAmount())
                .addressId(address.getId())
                .zipCode(address.getZipCode())
                .roadAddress(address.getRoadAddress())
                .detailAddress(address.getDetailAddress())
                .recipientName(address.getRecipientName())
                .recipientPhone(address.getRecipientPhone())
                .build();
    }
}
