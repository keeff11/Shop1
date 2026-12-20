# 📡 API 가이드

컨트롤러 코드 기준으로 정리한 전체 API 목록입니다(2026-12-20 기준 44개).
요청·응답의 세부 항목은 각 컨트롤러와 DTO 코드를 참고해 주세요.

* **기본 주소(로컬):** `http://localhost:8080` (경로 앞에 `/api`가 붙지 않습니다)
* **인증:** `Authorization: Bearer {accessToken}` 헤더 또는 `accessToken` 쿠키

## 공통 응답

```json
{ "success": true, "code": "OK", "data": {} }
```

실패하면 `success`가 `false`이고 `message`에 사유가 담깁니다. 값이 없는 항목은 응답에서 빠집니다.

| 상태 코드 | 의미 |
|---|---|
| 400 | 잘못된 요청 값 (없는 상품, 금액 불일치 등) |
| 401 | 토큰이 유효하지 않거나 만료됨 |
| 403 | 로그인하지 않았거나 권한이 없음 |
| 409 | 현재 상태에서 할 수 없는 요청 (재고 부족, 결제 기한 만료 등) |

아래 표에서 ✅는 로그인이 필요하다는 뜻입니다.

## 1. 인증

| 메서드 | 경로 | 설명 | 인증 |
|---|---|---|:---:|
| GET | `/auth/me` | 로그인 상태 조회 | ✅ |
| POST | `/auth/local/sign-up` | 이메일 회원가입 | |
| POST | `/auth/local/login` | 이메일 로그인 | |
| POST | `/auth/logout` | 로그아웃(쿠키 삭제) | |
| GET | `/auth/naver/state` | 네이버 로그인용 `state` 발급 | |
| GET | `/auth/{provider}/callback` | 소셜 로그인 콜백(웹). 처리 후 프론트로 이동 | |
| POST | `/auth/{provider}/callback` | 소셜 로그인 콜백(앱). 결과를 JSON으로 응답 | |
| POST | `/auth/{provider}/login` | 소셜 회원가입 완료. `Authorization`에 가입용 토큰 필요 | |
| GET | `/auth/check-email?email=` | 이메일 중복 확인 | |
| GET | `/auth/check-nickname?nickname=` | 닉네임 중복 확인 | |
| POST | `/auth/email/send-code?email=` | 이메일 인증 코드 발송 | |
| POST | `/auth/email/verify-code?email=&code=` | 이메일 인증 코드 확인 | |

`{provider}`는 `kakao` 또는 `naver`입니다. Access Token 재발급 API는 없습니다.

## 2. 회원

| 메서드 | 경로 | 설명 | 인증 |
|---|---|---|:---:|
| GET | `/user/my` | 내 정보 | ✅ |
| PUT | `/user/profile` | 프로필 수정. multipart: `nickname`, `profileImg`(선택) | ✅ |
| PATCH | `/user/my/password` | 비밀번호 변경 | ✅ |
| GET | `/user/addresses` | 배송지 목록 | ✅ |
| POST | `/user/addresses` | 배송지 등록 | ✅ |

## 3. 상품

| 메서드 | 경로 | 설명 | 인증 |
|---|---|---|:---:|
| GET | `/items` | 목록. `keyword`, `category`, `minPrice`, `maxPrice`, `sort`, `page`, `size` | |
| GET | `/items/all` | 전체 목록(페이징 없음, 테스트용) | |
| GET | `/items/{itemId}` | 상세. 조회수 집계 | |
| GET | `/items/category/{category}` | 카테고리별 목록 | |
| GET | `/items/ranking` | 인기 상품(60초 캐시) | |
| GET | `/items/search/autocomplete?keyword=` | 자동완성 | |
| POST | `/items/{itemId}/recent` | 최근 본 상품 기록. `Viewer-Id` 헤더 | |
| GET | `/items/recent` | 최근 본 상품 목록. `Viewer-Id` 헤더 | |
| GET | `/items/me` | 내가 등록한 상품 | ✅ |
| POST | `/items` | 등록. multipart: `request`(JSON), `images`(선택) | ✅ |
| PUT | `/items/{itemId}` | 수정(등록한 판매자만). multipart: `request`, `images`(선택) | ✅ |
| DELETE | `/items/{itemId}` | 삭제(등록한 판매자만) | ✅ |
| POST | `/items/search/sync` | 검색 색인 동기화(관리자) | ✅ |

`sort` 값은 `latest`, `priceHigh`, `priceLow`, `views`입니다.

## 4. 장바구니

| 메서드 | 경로 | 설명 | 인증 |
|---|---|---|:---:|
| GET | `/cart/list` | 목록 | ✅ |
| POST | `/cart/add` | 담기. 이미 있으면 수량만큼 더함 | ✅ |
| POST | `/cart/decrease/{itemId}` | 1개 줄이기. 1개였으면 삭제 | ✅ |
| POST | `/cart/remove/{itemId}` | 삭제 | ✅ |

## 5. 주문·결제

| 메서드 | 경로 | 설명 | 인증 |
|---|---|---|:---:|
| POST | `/orders/create` | 주문 생성. 재고를 15분 동안 잡아 둠 | ✅ |
| POST | `/orders/{orderId}/payments` | 결제 시작. 결제창 정보를 응답하며 재시도 가능 | ✅ |
| GET | `/orders/payment/approve` | 결제 승인. `Idempotency-Key` 헤더 필수 | ✅ |
| GET | `/orders/detail/{orderId}` | 주문 상세 | ✅ |
| GET | `/orders/list` | 내 주문 목록 | ✅ |

1. `/orders/create`로 주문을 만들고 `orderId`를 받습니다.
2. `/orders/{orderId}/payments`를 호출해 `sessionId`와 결제창 정보를 받습니다.
3. 결제창에서 돌아오면 `/orders/payment/approve`로 승인을 요청합니다. `orderId`, `sessionId`와 함께 결제사별 값(카카오 `pg_token`, 네이버 `paymentId`, 토스 `paymentKey`와 `amount`)을 보냅니다.

## 6. 쿠폰

| 메서드 | 경로 | 설명 | 인증 |
|---|---|---|:---:|
| POST | `/coupons` | 쿠폰 생성. 전체·카테고리 쿠폰은 관리자, 상품 쿠폰은 해당 상품 판매자 | ✅ |
| GET | `/coupons/my` | 내 쿠폰 | ✅ |

## 7. 리뷰

| 메서드 | 경로 | 설명 | 인증 |
|---|---|---|:---:|
| GET | `/reviews/items/{itemId}` | 상품별 리뷰 | |
| POST | `/reviews?orderItemId=` | 작성. multipart: `review`(JSON), `images`(선택) | ✅ |
| DELETE | `/reviews/{reviewId}` | 삭제 | ✅ |
