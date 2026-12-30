-- k6 부하 테스트용 회원 1~10,000번. k6의 VU 번호를 X-Member-Id로 쓴다.
-- 이미 있는 회원(시드의 1·2번)은 INSERT IGNORE로 건너뛰므로 여러 번 실행해도 결과가 같다.
-- mysql 클라이언트 기본 문자 집합이 latin1이면 한글 이름이 깨지므로 먼저 맞춘다.
SET NAMES utf8mb4;
-- WITH RECURSIVE는 기본으로 1,000번까지만 반복한다.
SET SESSION cte_max_recursion_depth = 10000;

INSERT IGNORE INTO member (id, email, password_hash, name)
WITH RECURSIVE n AS (SELECT 1 AS i UNION ALL SELECT i + 1 FROM n WHERE i < 10000)
SELECT i, CONCAT('k6-user', i, '@linkstage.local'), 'not-used', CONCAT('k6회원', i)
FROM n;
