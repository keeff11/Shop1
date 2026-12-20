package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.order.dto.*;
import com.kkh.shop_1.domain.order.entity.Payment;
import com.kkh.shop_1.domain.order.entity.PaymentType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class TossPayService implements PaymentService {

    @Value("${toss.secret}")
    private String secretKey;

    private final RestTemplate restTemplate;
    private static final String CONFIRM_URL = "https://api.tosspayments.com/v1/payments/confirm";

    @Override
    public PaymentType getPaymentType() {
        return PaymentType.TOSS_PAY;
    }

    @Override
    public PaymentReadyResponseDTO ready(PaymentReadyRequestDTO req) {
        String tossOrderId = "ORDER_" + req.getPartnerOrderId() + "_" + System.currentTimeMillis();
        log.info("TossPay Ready: Generated TossOrderId={}", tossOrderId);
        return PaymentReadyResponseDTO.builder()
                .tid(tossOrderId)
                .redirectUrl(null)
                .build();
    }

    @Override
    public PaymentApproveResponseDTO approve(PaymentApproveRequestDTO req) {
        HttpHeaders headers = new HttpHeaders();
        String encodedAuth = Base64.getEncoder().encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
        headers.set("Authorization", "Basic " + encodedAuth);
        headers.setContentType(MediaType.APPLICATION_JSON);

        Map<String, Object> params = new HashMap<>();
        params.put("paymentKey", req.getPaymentKey());
        params.put("orderId", req.getTid());
        params.put("amount", req.getAmount());

        log.info("[토스 승인 요청] orderId={}, amount={}, paymentKey={}", req.getTid(), req.getAmount(), req.getPaymentKey());

        try {
            ResponseEntity<Map> response = restTemplate.postForEntity(CONFIRM_URL, new HttpEntity<>(params, headers), Map.class);
            return PaymentApproveResponseDTO.builder().success(true).cancelKey(req.getPaymentKey()).build();

        } catch (HttpClientErrorException e) {
            String errorBody = e.getResponseBodyAsString();

            // DUPLICATED_ORDER_ID는 "이미 승인 또는 취소가 진행된 주문번호"라서, 무조건 성공으로 보면
            // 취소된 결제를 결제 완료로 처리할 수 있다. 실제 결제 상태를 조회해 승인 완료(DONE)일 때만 성공으로 본다.
            if (errorBody.contains("DUPLICATED_ORDER_ID")) {
                PaymentStatus status = inquireByOrderId(req.getTid());
                if (status == PaymentStatus.PAID) {
                    log.warn("▶ [토스 승인 무시] 이미 승인된 중복 요청입니다. (orderId={})", req.getTid());
                    return PaymentApproveResponseDTO.builder().success(true).cancelKey(req.getPaymentKey()).build();
                }
                log.error("토스 중복 주문번호 응답이지만 결제 완료 상태가 아닙니다. orderId={}, status={}", req.getTid(), status);
                throw new PaymentDeclinedException("토스 에러: 이미 처리된 주문번호입니다. (status=" + status + ")");
            }

            // 4xx: 토스가 승인하지 않았다 (잘못된 paymentKey, 금액 불일치, 인증 만료 등)
            log.error("토스 결제 승인 실패 (HTTP {}): {}", e.getStatusCode(), errorBody);
            throw new PaymentDeclinedException("토스 에러: " + errorBody, e);
        } catch (Exception e) {
            log.error("시스템 에러: {}", e.getMessage());
            throw new RuntimeException("결제 승인 중 알 수 없는 오류 발생", e);
        }
    }

    /**
     * 토스 결제 상태 조회 (orderId 기준). approve() 호출 직후 서버가 죽어 우리 DB에 반영되지 못한 결제를
     * 정합성 배치가 나중에 복구할 수 있도록 실제 토스 쪽 상태를 확인한다.
     * https://docs.tosspayments.com/reference#단건-결제-조회 (orderId로 조회)
     */
    @Override
    public PaymentStatus inquire(Payment payment) {
        return inquireByOrderId(payment.getTid());
    }

    private PaymentStatus inquireByOrderId(String tossOrderId) {
        String url = "https://api.tosspayments.com/v1/payments/orders/" + tossOrderId;

        HttpHeaders headers = new HttpHeaders();
        String encodedAuth = Base64.getEncoder().encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
        headers.set("Authorization", "Basic " + encodedAuth);

        try {
            ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
            Map<String, Object> body = response.getBody();
            String status = body != null ? (String) body.get("status") : null;

            if ("DONE".equals(status)) {
                return PaymentStatus.PAID;
            }
            if ("CANCELED".equals(status) || "ABORTED".equals(status) || "EXPIRED".equals(status) || "PARTIAL_CANCELED".equals(status)) {
                return PaymentStatus.NOT_PAID;
            }
            // READY, IN_PROGRESS 등: 아직 결론이 안 난 상태이므로 다음 주기에 다시 확인
            log.warn("토스 결제 상태 미확정. orderId={}, status={}", tossOrderId, status);
            return PaymentStatus.UNKNOWN;

        } catch (HttpClientErrorException.NotFound e) {
            // 승인 시도 자체가 토스에 남아있지 않음 = 결제된 적 없음
            return PaymentStatus.NOT_PAID;
        } catch (Exception e) {
            log.error("토스 결제 상태 조회 실패. orderId={}", tossOrderId, e);
            return PaymentStatus.UNKNOWN;
        }
    }

    @Override
    public void cancel(String paymentKey, String cancelReason, Integer cancelAmount) {
        HttpHeaders headers = new HttpHeaders();
        String encodedAuth = Base64.getEncoder().encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
        headers.set("Authorization", "Basic " + encodedAuth);
        headers.setContentType(MediaType.APPLICATION_JSON);

        Map<String, Object> params = new HashMap<>();
        params.put("cancelReason", cancelReason);
        if (cancelAmount != null) {
            params.put("cancelAmount", cancelAmount);
        }

        String cancelUrl = "https://api.tosspayments.com/v1/payments/" + paymentKey + "/cancel";

        try {
            restTemplate.postForEntity(cancelUrl, new HttpEntity<>(params, headers), Map.class);
            log.info("▶ [토스 결제 취소 완료] paymentKey={}, reason={}", paymentKey, cancelReason);

        } catch (HttpClientErrorException e) {
            String errorBody = e.getResponseBodyAsString();

            if (errorBody.contains("NOT_CANCELABLE_PAYMENT")) {
                log.warn("▶ [토스 취소 무시] 이미 취소되었거나 취소 불가능한 결제입니다. (paymentKey={})", paymentKey);
                return;
            }

            log.error("🚨 토스 결제 취소 실패: {}", errorBody);
            throw new RuntimeException("결제 취소 API 오류", e);

        } catch (Exception e) {
            log.error("🚨 토스 결제 취소 시스템 실패: {}", e.getMessage());
            throw new RuntimeException("결제 취소(보상 트랜잭션) 중 시스템 오류 발생", e);
        }
    }
}