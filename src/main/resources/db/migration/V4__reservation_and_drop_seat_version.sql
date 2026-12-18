-- 예매. 좌석 하나에 한 행이다. 결제 승인의 DB 확정에서 쓴다.
-- 예매 취소 컬럼(cancel_requested_at, cancel_reason, canceled_at)은 예매 취소를 만들 때 더한다.
-- 예매를 지우는 기능이 없어 deleted_at은 두지 않는다.
CREATE TABLE reservation (
    id               BIGINT      NOT NULL AUTO_INCREMENT,
    member_id        BIGINT      NOT NULL,
    schedule_seat_id BIGINT      NOT NULL,
    hold_group_id    BIGINT      NOT NULL,
    payment_id       BIGINT      NOT NULL,
    status           VARCHAR(30) NOT NULL,
    -- CONFIRMED면 schedule_seat_id, 아니면 NULL. NULL은 UNIQUE에 걸리지 않는다.
    -- 같은 좌석의 CONFIRMED 예매가 둘이 되면 DB가 거부한다. 취소된 좌석은 다시 팔 수 있다.
    active_seat_uk   BIGINT GENERATED ALWAYS AS (CASE WHEN status = 'CONFIRMED' THEN schedule_seat_id END) STORED,
    confirmed_at     DATETIME(6) NOT NULL,
    created_at       DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at       DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_reservation_active_seat (active_seat_uk),
    CONSTRAINT fk_reservation_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT fk_reservation_schedule_seat FOREIGN KEY (schedule_seat_id) REFERENCES schedule_seat (id),
    CONSTRAINT fk_reservation_hold_group FOREIGN KEY (hold_group_id) REFERENCES hold_group (id),
    CONSTRAINT fk_reservation_payment FOREIGN KEY (payment_id) REFERENCES payment (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

-- 같은 좌석의 충돌은 hold.lua, confirm.lua, active_seat_uk가 막는다. 낙관적 잠금 칸이 할 일이 없다.
ALTER TABLE schedule_seat DROP COLUMN version;
