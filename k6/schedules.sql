-- k6로 재는 공연 하나와 회차 네 개. 회차 번호가 좌석 수와 같다: 50, 500, 3000, 10000.
-- 시드의 1·2번 회차는 쓰지 않는다. 재기 전에 회차를 초기화하는데, 그러면 손으로 시험한 예매가 지워진다.
-- 고정 id와 INSERT IGNORE라서 여러 번 실행해도 결과가 같다.
SET NAMES utf8mb4;
SET SESSION cte_max_recursion_depth = 10000;

INSERT IGNORE INTO `show` (id, created_by_id, title, description, venue_name, open_at, max_tickets_per_order, status)
VALUES (1000, 1, 'k6 측정용 공연', '부하 테스트에서만 쓴다', 'k6홀', '2026-10-01 20:00:00', 4, 'ON_SALE');

INSERT IGNORE INTO schedule (id, show_id, starts_at, sales_close_at, status)
VALUES (50, 1000, '2027-12-31 19:00:00', '2027-12-31 19:00:00', 'ON_SALE'),
       (500, 1000, '2027-12-31 19:00:00', '2027-12-31 19:00:00', 'ON_SALE'),
       (3000, 1000, '2027-12-31 19:00:00', '2027-12-31 19:00:00', 'ON_SALE'),
       (10000, 1000, '2027-12-31 19:00:00', '2027-12-31 19:00:00', 'ON_SALE');

INSERT IGNORE INTO seat_grade (id, show_id, name, price)
VALUES (1000, 1000, 'R', 110000);

-- 좌석 10,000개. 번호는 100001~110000이다. 한 줄에 100석씩 놓는다.
INSERT IGNORE INTO seat (id, show_id, seat_grade_id, section, row_label, seat_no)
WITH RECURSIVE n AS (SELECT 1 AS i UNION ALL SELECT i + 1 FROM n WHERE i < 10000)
SELECT 100000 + i, 1000, 1000, '1층', CONCAT(FLOOR((i - 1) / 100) + 1, '열'), ((i - 1) % 100) + 1
FROM n;

-- 회차마다 앞에서부터 회차 번호만큼의 좌석을 판다.
INSERT IGNORE INTO schedule_seat (schedule_id, seat_id)
SELECT sc.id, s.id
FROM schedule sc
         JOIN seat s ON s.show_id = sc.show_id AND s.id <= 100000 + sc.id
WHERE sc.show_id = 1000;
