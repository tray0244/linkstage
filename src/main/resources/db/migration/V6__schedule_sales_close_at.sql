-- 회차마다 예매를 끝내는 시각을 적는다. 요일에 따라 끝내는 시각이 달라서 "공연 시작 몇 시간 전" 규칙 하나로 맞출 수 없다.
-- 이미 있는 회차는 공연 시작 시각으로 채운다.
ALTER TABLE schedule ADD COLUMN sales_close_at DATETIME(6) NULL AFTER starts_at;

UPDATE schedule SET sales_close_at = starts_at;

ALTER TABLE schedule MODIFY COLUMN sales_close_at DATETIME(6) NOT NULL;
