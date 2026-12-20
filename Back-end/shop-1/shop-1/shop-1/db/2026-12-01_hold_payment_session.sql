-- =====================================================================
-- 홀드 / 결제 세션 분리 마이그레이션 (2026-12-01)
--
-- spring.jpa.hibernate.ddl-auto=update 가 알아서 해 주는 것:
--   - payment 테이블 생성
--   - orders.expires_at, user_coupon.reserved_order_id 컬럼 추가
--
-- ddl-auto=update 가 해 주지 않는 것 (이 파일로 직접 실행):
--   - orders.status 의 허용 값 목록(H2: CHECK 제약 / MySQL: ENUM 컬럼)에
--     새 상태 APPROVING, EXPIRED 추가.
--     안 하면 승인 시작(APPROVING)·홀드 만료(EXPIRED) 저장이 제약 위반으로 실패한다.
--
-- 앱을 새 코드로 한 번 띄운 뒤(테이블/컬럼 생성) 실행해도 되고, 먼저 실행해도 된다.
-- =====================================================================


-- ---------------------------------------------------------------- H2
-- 1) 현재 status CHECK 제약 이름 확인 (이름은 DB마다 다르다. 예: CONSTRAINT_8B)
SELECT cc.CONSTRAINT_NAME, cc.CHECK_CLAUSE
FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc
JOIN INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc ON cc.CONSTRAINT_NAME = tc.CONSTRAINT_NAME
WHERE tc.TABLE_NAME = 'ORDERS' AND cc.CHECK_CLAUSE LIKE '"STATUS"%';

-- 2) 위에서 나온 이름으로 기존 제약 삭제 후 새 값이 들어간 제약 추가
-- ALTER TABLE ORDERS DROP CONSTRAINT <위에서_확인한_이름>;
ALTER TABLE ORDERS ADD CONSTRAINT CK_ORDERS_STATUS CHECK (STATUS IN (
    'PAYMENT_PENDING', 'APPROVING', 'PAID', 'EXPIRED', 'CANCELLED', 'SHIPPING', 'DELIVERED', 'CANCELED'));


-- ---------------------------------------------------------------- MySQL
-- Hibernate 6 은 MySQL 에서 enum 필드를 ENUM 컬럼으로 만든다.
-- ALTER TABLE orders MODIFY COLUMN status
--     ENUM('PAYMENT_PENDING','APPROVING','PAID','EXPIRED','CANCELLED','SHIPPING','DELIVERED','CANCELED') NOT NULL;


-- ---------------------------------------------------------------- 기존 결제 대기 주문 (확인용)
-- expires_at 이 없는 PAYMENT_PENDING 주문은 이전 흐름에서 PG 결제창까지 열렸던 주문이다.
-- PG 확인 없이 만료시키면 "결제는 됐는데 주문은 만료" 어긋남이 생길 수 있어 홀드 만료 배치가 건드리지 않는다.
-- 개수/기간을 확인하고, 테스트 데이터라면 직접 정리한다.
SELECT COUNT(*) AS legacy_pending, MIN(order_date), MAX(order_date)
FROM orders
WHERE status = 'PAYMENT_PENDING' AND expires_at IS NULL;
