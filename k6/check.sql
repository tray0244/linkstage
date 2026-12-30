-- k6를 돌린 뒤 회차 하나의 결과를 센다. 회차 번호는 @schedule_id로 받는다 (run.sh가 넣는다).
SELECT (SELECT COUNT(*)
        FROM reservation r JOIN schedule_seat ss ON ss.id = r.schedule_seat_id
        WHERE ss.schedule_id = @schedule_id AND r.status = 'CONFIRMED')            AS reserved,
       -- 확정된 예매가 둘 이상인 좌석. 0이어야 한다
       (SELECT COUNT(*)
        FROM (SELECT 1
              FROM reservation r JOIN schedule_seat ss ON ss.id = r.schedule_seat_id
              WHERE ss.schedule_id = @schedule_id AND r.status = 'CONFIRMED'
              GROUP BY ss.id HAVING COUNT(*) > 1) d)                               AS double_reserved,
       -- 살아 있는 선점이 둘 이상인 좌석. 0이어야 한다. 예매와 달리 DB의 UNIQUE가 막아 주지 않는다
       (SELECT COUNT(*)
        FROM (SELECT 1
              FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id
              WHERE g.schedule_id = @schedule_id AND g.status IN ('HOLDING', 'CONFIRMED')
              GROUP BY sh.schedule_seat_id HAVING COUNT(*) > 1) d)                 AS double_held,
       (SELECT COUNT(*)
        FROM seat_hold sh JOIN hold_group g ON g.id = sh.hold_group_id
        WHERE g.schedule_id = @schedule_id AND g.status IN ('HOLDING', 'CONFIRMED')) AS held,
       (SELECT COUNT(*)
        FROM payment p JOIN hold_group g ON g.id = p.hold_group_id
        WHERE g.schedule_id = @schedule_id AND p.status = 'APPROVED')              AS approved,
       -- 승인했다가 환불한 결제. 0이어야 한다
       (SELECT COUNT(*)
        FROM payment p JOIN hold_group g ON g.id = p.hold_group_id
        WHERE g.schedule_id = @schedule_id AND p.status = 'CANCELED')              AS refunded;
