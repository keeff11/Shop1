package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.order.dto.PaymentApproveRequestDTO;
import com.kkh.shop_1.domain.order.dto.PaymentApproveResponseDTO;
import com.kkh.shop_1.domain.order.dto.PaymentReadyRequestDTO;
import com.kkh.shop_1.domain.order.dto.PaymentReadyResponseDTO;
import com.kkh.shop_1.domain.order.entity.Payment;
import com.kkh.shop_1.domain.order.entity.PaymentType;

public interface PaymentService {

    PaymentReadyResponseDTO ready(PaymentReadyRequestDTO request);

    /**
     * @throws PaymentDeclinedException PG가 승인하지 않았다고 분명히 답한 경우
     * @throws RuntimeException 그 밖의 오류(타임아웃 등) — 실제 승인 여부를 알 수 없다
     */
    PaymentApproveResponseDTO approve(PaymentApproveRequestDTO request);

    void cancel(String paymentKey, String cancelReason, Integer cancelAmount);

    /**
     * PG사 기준으로 이 결제 시도의 실제 결제 상태를 조회한다.
     * (승인을 부르러 간 뒤 결과가 DB에 반영되지 못한 결제를 정합성 배치가 확정하는 데 사용)
     */
    PaymentStatus inquire(Payment payment);

    PaymentType getPaymentType();
}
