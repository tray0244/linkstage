-- 좌석 확정 되돌리기. 결제를 취소할 때 confirm.lua가 확정한 좌석을 지운다.
-- KEYS[1..n] = 좌석 상태 키
-- ARGV[1] = requestId
-- 반환: 지운 좌석 수

local deleted = 0
for i = 1, #KEYS do
	-- 값이 내 확정(RESERVED:requestId)일 때만 지운다. 다른 사람이 잡았거나 확정한 좌석은 건드리지 않는다.
	if redis.call('GET', KEYS[i]) == 'RESERVED:' .. ARGV[1] then
		redis.call('DEL', KEYS[i])
		deleted = deleted + 1
	end
end
return deleted
