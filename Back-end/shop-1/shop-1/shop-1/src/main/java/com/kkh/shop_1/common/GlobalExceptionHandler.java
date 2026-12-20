package com.kkh.shop_1.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 *
 * 서비스가 사용자에게 보여줄 문구로 던지는 예외를 ApiResponse.fail 형식({ success:false, code, message })으로 내려준다.
 * (프론트 fetchApi는 응답 본문의 message를 그대로 토스트로 보여준다)
 *
 * 여기서 다루지 않는 예외(인증/인가, 예상하지 못한 오류 등)는 기존처럼 Spring 기본 처리에 맡긴다.
 *
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 잘못된 요청 값 (존재하지 않는 주문, 금액 불일치, 형식 오류 등) */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgument(IllegalArgumentException e) {
        log.warn("잘못된 요청: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.fail("BAD_REQUEST", e.getMessage()));
    }

    /** 현재 상태에서 할 수 없는 요청 (결제 기한 만료, 결제 거절, 재고 부족, 처리 중인 요청 등) */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalState(IllegalStateException e) {
        log.warn("처리할 수 없는 상태: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiResponse.fail("CONFLICT", e.getMessage()));
    }

    /** 다른 사용자의 리소스 접근 */
    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<ApiResponse<Void>> handleSecurity(SecurityException e) {
        log.warn("권한 없는 접근: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.fail("FORBIDDEN", e.getMessage()));
    }
}
