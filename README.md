# 🛒 Shop1

상품 검색부터 장바구니, 주문, 간편결제, 리뷰까지 구현한 **1인 개발 이커머스 프로젝트**입니다.
재고와 결제처럼 동시에 요청이 몰리거나 외부 서비스가 실패할 때도 데이터가 어긋나지 않게 만드는 데 집중했습니다.

📚 **상세 포트폴리오:** [Notion](https://quasar-carnation-faa.notion.site/8b6636b4e262432bae9359e4948b8826?pvs=74)

> 학습·포트폴리오용 프로젝트이며 실사용자 트래픽은 없습니다. 아래 성능 수치는 모두 로컬에서 측정한 값입니다.

## 📚 문서

* [요구사항 정의서](./docs/REQUIREMENTS.md)
* [기술 의사결정](./docs/TECH_DECISIONS.md)
* [트러블슈팅](./docs/TROUBLESHOOTING.md)
* [API 가이드](./docs/API_GUIDE.md)

## 🛠 기술 스택

| 영역 | 기술 | 용도 |
|---|---|---|
| 백엔드 | Java 17, Spring Boot 3.2, JPA, QueryDSL | REST API, 검색 조건별 동적 쿼리 |
| 데이터 | MySQL 8, H2(로컬·테스트) | 주 저장소 |
| 캐시·락 | Redis, Redisson | 캐시, 분산 락, 인기 상품 랭킹, 멱등성 키 |
| 검색 | Elasticsearch 7.17 (Nori) | 한글 검색, 자동완성 |
| 프론트 | Next.js 16, React 19, TypeScript | 웹 화면 |
| 모바일 | Expo 54, React Native 0.81 | 모바일 앱 |
| 인프라 | Docker Compose, GitHub Actions, AWS EC2 | 테스트와 배포 |

인증은 서버 세션 없이 JWT로 처리합니다.

```mermaid
flowchart LR
    Web[Next.js 웹] --> API[Spring Boot API]
    App[React Native 앱] --> API
    API --> MySQL[(MySQL)]
    API --> Redis[(Redis)]
    API --> ES[(Elasticsearch)]
    API --> S3[NCP Object Storage]
    API --> PG[카카오페이 · 네이버페이 · 토스]
```

## 🖼 화면

로컬에서 테스트 데이터로 실행한 화면입니다.

| 인기 상품 | 검색 자동완성 |
|:---:|:---:|
| ![인기 상품 10개를 순위대로 보여 주는 홈 화면](./docs/screenshots/home.png) | ![검색창에 Blue를 입력해 추천 상품이 나온 화면](./docs/screenshots/search.png) |
| **결제** | **결제 재시도** |
| ![배송지와 결제 수단을 고르는 결제 화면](./docs/screenshots/payment.png) | ![결제 대기 중인 주문을 다시 결제할 수 있는 주문 상세 화면](./docs/screenshots/order-detail.png) |

## ✨ 주요 기능

* **상품:** 등록·수정·삭제, 조건 검색과 페이징, 초성 검색과 자동완성, 인기 상품, 최근 본 상품
* **주문·결제:** 재고 홀드, 카카오페이·네이버페이·토스 결제, 결제 실패 후 재시도
* **회원:** 이메일 가입, 카카오·네이버 로그인, 프로필·비밀번호 변경, 배송지
* **그 외:** 장바구니, 쿠폰, 이미지 리뷰와 평점

## 🔥 해결한 문제

### 1. 동시 주문에서 커넥션 풀이 고갈되던 문제

* **문제:** 락을 잡은 트랜잭션이 DB 커넥션을 쥔 채 새 커넥션을 기다려, 동시 주문 요청 100개 중 10% 남짓만 성공했습니다.
* **해결:** 락 획득과 PG 호출을 트랜잭션 밖으로 옮기고, DB 변경만 짧은 트랜잭션(`OrderTxHandler`)으로 나눴습니다. 여러 상품을 주문할 때는 상품 ID 순서로 락을 잡아 교착을 막았습니다.
* **결과:** 동시 요청 100개와 200개가 모두 성공했습니다(평균 584ms, 1,212ms).
* **측정 조건:** 로컬, JMeter, 계정 1개로 주문 생성 API 호출, 각 1회. 개선 전 수치는 원본 측정 파일 없이 문서 기록만 남아 있습니다.

### 2. 결제는 승인됐는데 주문에 반영되지 않는 문제

* **문제:** PG 승인 직후 서버나 DB에 장애가 나면, 돈은 빠져나갔는데 주문은 결제 대기로 남을 수 있습니다.
* **해결:**
  * PG에 승인을 요청하기 전에 "승인 중" 상태를 먼저 저장합니다.
  * 1분마다 도는 배치가 결과가 불확실한 결제를 PG에 조회해 주문 상태를 맞춥니다.
  * 결제 완료 이벤트는 주문과 같은 트랜잭션에 저장해 두고 나중에 발행합니다(Outbox 패턴).
  * `Idempotency-Key` 헤더로 같은 승인 요청이 두 번 처리되지 않게 합니다.
* **검증:** 단위 테스트로 확인했습니다. 실제 PG 테스트 결제로 전체 과정을 확인하는 일은 남아 있습니다.

### 3. 인기 상품 조회 성능과 조회수 집계

* **문제:** 인기 상품을 조회할 때마다 DB를 읽었고, 상세 조회가 캐시에 적중하면 조회수가 집계되지 않았습니다.
* **해결:** 인기 상품 결과를 Redis에 60초 동안 캐시했습니다. 조회수는 Redis에 모았다가 1분마다 DB에 반영합니다.
* **결과:** 인기 상품 조회 응답 시간이 15.2ms에서 9.4ms로 줄었습니다.
* **측정 조건:** 로컬, 동시 50, 회당 20,000요청, 개선 전 6회·개선 후 3회 측정.

### 4. 메모리 1GB 서버에서 프로세스가 강제 종료되던 문제

* **문제:** EC2 한 대에 MySQL, Redis, Elasticsearch, 백엔드, 프론트를 함께 띄우자 메모리가 부족해 프로세스가 종료됐습니다.
* **해결:** Swap 메모리를 추가하고 백엔드와 Elasticsearch의 최대 힙을 각각 512MB로 제한했습니다.

## 🤖 AI 도구 사용

2026년 8월부터 Claude Code를 함께 사용했습니다. 함께 작성한 커밋에는 `Co-Authored-By: Claude` 표시가 있습니다.

## ✅ 테스트

백엔드 테스트는 localhost:6379의 Redis만 있으면 실행됩니다. DB는 인메모리 H2를 쓰고, 외부 API 키는 필요 없습니다.

```bash
docker run -d -p 6379:6379 redis:7-alpine

cd Back-end/shop-1/shop-1/shop-1
./gradlew test
```

GitHub Actions가 `main`으로 향하는 PR과 `main` push마다 전체 테스트를 실행하며, 통과해야 배포됩니다.

## 🏃 실행 방법

### 1. 저장소 받기

```bash
git clone https://github.com/keeff11/Shop1.git
cd Shop1
```

### 2. 환경 변수

저장소 루트의 `.env`:

| 구분 | 변수 |
|---|---|
| 공통 | `MYSQL_ROOT_PASSWORD`, `FRONTEND_URL`, `JWT_SECRET_KEY`(32자 이상) |
| 소셜 로그인 | `KAKAO_API_KEY`, `NAVER_CLIENT_ID`, `NAVER_CLIENT_SECRET` |
| 이미지 저장소 | `NCP_S3_ACCESS_KEY`, `NCP_S3_SECRET_KEY` |
| 결제 | `KAKAOPAY_SECRET`, `NAVERPAY_CLIENT_ID`, `NAVERPAY_CLIENT_SECRET`, `NAVERPAY_CHAIN_ID`, `NAVERPAY_PARTNER_ID`, `TOSS_CLIENT_KEY`, `TOSS_SECRET_KEY` |
| 메일 | `GMAIL_SMTP_USERNAME`, `GMAIL_SMTP_APP_PASSWORD` |

`Front-end/frontend/.env.local`:

```properties
NEXT_PUBLIC_API_BASE_URL=http://localhost:8080
NEXT_PUBLIC_KAKAO_AUTH_URL=
NEXT_PUBLIC_KAKAO_REST_KEY=
NEXT_PUBLIC_NAVER_AUTH_URL=
NEXT_PUBLIC_NAVER_CLIENT_ID=
NEXT_PUBLIC_TOSS_CLIENT_KEY=
```

### 3. 백엔드 설정 파일

`Back-end/shop-1/shop-1/shop-1/src/main/resources/`에서 `application.properties.example`을 `application.properties`로 복사합니다.
예시 파일은 로컬 H2 기준이므로, Docker Compose의 MySQL을 쓰려면 DB 설정을 아래처럼 바꿉니다.

```properties
spring.datasource.url=jdbc:mysql://${DB_HOST}:3306/shop1
spring.datasource.username=${DB_USERNAME}
spring.datasource.password=${DB_PASSWORD}
spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver
```

### 4. 실행

```bash
docker compose up -d --build
```

웹은 http://localhost:3000, API는 http://localhost:8080 입니다.

2026-12-01 이전 버전의 DB를 이어서 쓴다면 [마이그레이션 SQL](./Back-end/shop-1/shop-1/shop-1/db/2026-12-01_hold_payment_session.sql)을 먼저 적용해야 합니다.

## 📊 ERD

초기 설계 기준이며, 이후 추가된 결제 시도(`payment`)와 Outbox 테이블은 빠져 있습니다.

![ERD](Shop1_DB.png)
