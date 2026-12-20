package com.kkh.shop_1.domain.order.service;

import com.kkh.shop_1.domain.order.dto.*;
import com.kkh.shop_1.domain.order.entity.Payment;
import com.kkh.shop_1.domain.order.entity.PaymentType;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class KakaoPayService implements PaymentService {

    @Value("${kakaopay.cid}")
    private String cid;

    @Value("${kakaopay.secret}")
    private String secretKey;

    private final RestTemplate restTemplate;

    private static final String READY_URL = "https://open-api.kakaopay.com/online/v1/payment/ready";
    private static final String APPROVE_URL = "https://open-api.kakaopay.com/online/v1/payment/approve";
    private static final String CANCEL_URL = "https://open-api.kakaopay.com/online/v1/payment/cancel";
    private static final String ORDER_URL = "https://open-api.kakaopay.com/online/v1/payment/order";

    @Override
    public PaymentType getPaymentType() {
        return PaymentType.KAKAO_PAY;
    }

    @Override
    public PaymentReadyResponseDTO ready(PaymentReadyRequestDTO req) {
        HttpHeaders headers = createHeaders();
        KakaoReadyRequest kakaoReq = KakaoReadyRequest.of(cid, req);
        HttpEntity<KakaoReadyRequest> entity = new HttpEntity<>(kakaoReq, headers);

        try {
            ResponseEntity<Map> response = restTemplate.postForEntity(READY_URL, entity, Map.class);
            Map<String, Object> body = response.getBody();
            if (body == null) throw new RuntimeException("카카오페이 응답이 비어있습니다.");

            return PaymentReadyResponseDTO.builder()
                    .tid((String) body.get("tid"))
                    .redirectUrl(extractRedirectUrl(body))
                    .build();
        } catch (Exception e) {
            log.error("KakaoPay Ready Failed: {}", e.getMessage());
            throw new RuntimeException("결제 준비 중 오류가 발생했습니다.", e);
        }
    }

    @Override
    public PaymentApproveResponseDTO approve(PaymentApproveRequestDTO req) {
        HttpHeaders headers = createHeaders();

        Map<String, String> params = new HashMap<>();
        params.put("cid", cid);
        params.put("tid", req.getTid());
        params.put("partner_order_id", req.getPartnerOrderId());
        params.put("partner_user_id", req.getPartnerUserId());
        params.put("pg_token", req.getPgToken());

        HttpEntity<Map<String, String>> entity = new HttpEntity<>(params, headers);

        try {
            ResponseEntity<Map> response = restTemplate.postForEntity(APPROVE_URL, entity, Map.class);
            Map<String, Object> body = response.getBody();
            if (body == null) throw new RuntimeException("승인 응답이 비어있습니다.");

            log.info("KakaoPay Approve Success: TID={}", body.get("tid"));
            return PaymentApproveResponseDTO.builder().success(true).cancelKey(req.getTid()).build();
        } catch (HttpClientErrorException e) {
            // 4xx: 카카오가 요청을 처리하지 않고 거절했다 (잘못된 pg_token, 만료된 tid 등)
            log.error("KakaoPay Approve Declined (HTTP {}): {}", e.getStatusCode(), e.getResponseBodyAsString());
            throw new PaymentDeclinedException("카카오페이가 결제를 승인하지 않았습니다.", e);
        } catch (Exception e) {
            log.error("KakaoPay Approve Failed: {}", e.getMessage());
            throw new RuntimeException("결제 승인 과정에서 오류가 발생했습니다.", e);
        }
    }

    /**
     * 카카오페이 결제 주문 조회 (cid + tid 기준). approve() 호출 직후 서버가 죽어 우리 DB에 반영되지 못한
     * 결제를 정합성 배치가 나중에 복구할 수 있도록 실제 카카오 쪽 상태를 확인한다.
     *
     * 실제 호출로 확인함: 이 엔드포인트는 GET+쿼리파라미터가 아니라 POST+JSON body만 받는다
     * (GET으로 보내면 -404 "리소스 미존재" 응답).
     */
    @Override
    public PaymentStatus inquire(Payment payment) {
        HttpHeaders headers = createHeaders();

        Map<String, String> params = new HashMap<>();
        params.put("cid", cid);
        params.put("tid", payment.getTid());

        HttpEntity<Map<String, String>> entity = new HttpEntity<>(params, headers);

        try {
            ResponseEntity<Map> response = restTemplate.postForEntity(ORDER_URL, entity, Map.class);
            Map<String, Object> body = response.getBody();
            String status = body != null ? (String) body.get("status") : null;

            if ("SUCCESS_PAYMENT".equals(status)) {
                return PaymentStatus.PAID;
            }
            if ("READY".equals(status)) {
                // 아직 결제 진행 중일 수 있음 -> 다음 주기에 다시 확인
                return PaymentStatus.UNKNOWN;
            }
            // CANCEL_PAYMENT, PART_CANCEL_PAYMENT, QUIT_PAYMENT 등
            return PaymentStatus.NOT_PAID;

        } catch (Exception e) {
            log.error("카카오페이 결제 상태 조회 실패. tid={}", payment.getTid(), e);
            return PaymentStatus.UNKNOWN;
        }
    }

    @Override
    public void cancel(String paymentKey, String cancelReason, Integer cancelAmount) {
        HttpHeaders headers = createHeaders();

        Map<String, Object> params = new HashMap<>();
        params.put("cid", cid);
        params.put("tid", paymentKey); // 카카오페이는 준비 단계에서 발급받은 tid를 결제 키로 사용합니다.
        params.put("cancel_amount", cancelAmount);
        params.put("cancel_tax_free_amount", 0);

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(params, headers);

        try {
            restTemplate.postForEntity(CANCEL_URL, entity, Map.class);
            log.info("카카오페이 결제 취소 완료 tid={}, reason={}", paymentKey, cancelReason);
        } catch (Exception e) {
            log.error("카카오페이 결제 취소 실패: {}", e.getMessage());
            throw new RuntimeException("카카오페이 결제 취소 중 오류가 발생했습니다.", e);
        }
    }

    private HttpHeaders createHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Authorization", "SECRET_KEY " + secretKey);
        return headers;
    }

    private String extractRedirectUrl(Map<String, Object> res) {
        String pcUrl = (String) res.get("next_redirect_pc_url");
        String mobileUrl = (String) res.get("next_redirect_mobile_url");
        return pcUrl != null ? pcUrl : mobileUrl;
    }

    @Getter
    @RequiredArgsConstructor(staticName = "of")
    private static class KakaoReadyRequest {
        private final String cid;
        private final String partner_order_id;
        private final String partner_user_id;
        private final String item_name;
        private final Integer quantity;
        private final Integer total_amount;
        private final Integer tax_free_amount = 0;
        private final String approval_url;
        private final String cancel_url;
        private final String fail_url;

        public static KakaoReadyRequest of(String cid, PaymentReadyRequestDTO req) {
            return new KakaoReadyRequest(cid, req.getPartnerOrderId(), req.getPartnerUserId(), req.getItemName(), req.getQuantity(), req.getTotalAmount(), req.getApprovalUrl(), req.getCancelUrl(), req.getFailUrl());
        }
    }
}