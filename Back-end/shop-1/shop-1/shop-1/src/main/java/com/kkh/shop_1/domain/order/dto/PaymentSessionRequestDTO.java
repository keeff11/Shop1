package com.kkh.shop_1.domain.order.dto;

import com.kkh.shop_1.domain.order.entity.PaymentType;
import lombok.*;

/**
 * 결제 세션(결제 시도) 생성 요청.
 * approvalUrl의 {orderId}, {sessionId}는 서버가 실제 값으로 치환한다. 카카오(pg_token)·네이버(paymentId)는
 * 이 URL 뒤에 자기 파라미터를 덧붙여 돌려보낸다.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PaymentSessionRequestDTO {

    private PaymentType paymentType;
    private String approvalUrl;
    private String cancelUrl;
    private String failUrl;
}
