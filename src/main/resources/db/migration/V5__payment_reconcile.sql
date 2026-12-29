-- 대사 배치의 결과. 배치가 결제 하나의 확인을 끝내면 두 칸을 함께 적는다.
-- 둘 다 NULL이면 아직 확인이 끝나지 않은 결제다. 배치는 이런 결제만 본다.
ALTER TABLE payment
    ADD COLUMN reconciled_at    DATETIME(6) NULL AFTER approved_at,
    -- MATCHED, REFUNDED, RESERVATION_REMAINS
    ADD COLUMN reconcile_result VARCHAR(30) NULL AFTER reconciled_at;
