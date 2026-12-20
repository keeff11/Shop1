package com.kkh.shop_1.domain.order.dto;

import com.kkh.shop_1.domain.order.entity.PaymentType;
import lombok.*;

import java.time.LocalDateTime;

@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentSessionResponseDTO {

    private Long orderId;
    /** 결제 시도 id. 승인 요청 때 그대로 돌려보낸다. */
    private Long sessionId;
    private PaymentType paymentType;
    /** 카카오 tid, 네이버 reserveId, 토스 orderId (토스 SDK의 orderId로 넘긴다) */
    private String tid;
    /** 카카오·네이버 결제창 URL (토스는 null — 프론트가 SDK로 결제창을 연다) */
    private String redirectUrl;
    /** 결제창에 넘길 금액. 화면 계산값이 아니라 이 값을 쓴다. */
    private Integer amount;
    private String orderName;
    private LocalDateTime expiresAt;
}
