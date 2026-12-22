-- hand_over_reservation.lua
-- 예약이 쥔 수량을 다른 예약으로 옮긴다. available은 바뀌지 않는다.
local key = KEYS[1]
local quantity = tonumber(ARGV[1])
local from_key = 'inventory:reservation:' .. ARGV[2]
local to_key = 'inventory:reservation:' .. ARGV[3]
local now = ARGV[4] or ''

local available = tonumber(redis.call('HGET', key, 'available') or 0)
local reserved = tonumber(redis.call('HGET', key, 'reserved') or 0)
local total = tonumber(redis.call('HGET', key, 'total') or 0)

if quantity <= 0 then
    return cjson.encode({
        status = "ERROR",
        code = "INVALID_QUANTITY",
        message = "Quantity must be positive"
    })
end

-- 재시도할 때 새 예약이 이미 확정되거나 취소됐을 수 있다. 어느 쪽이든 옮기는 일은 끝난 상태다.
if redis.call('EXISTS', to_key) == 1 then
    return cjson.encode({
        status = "SUCCESS",
        code = "IDEMPOTENT_HAND_OVER",
        message = "Reservation already handed over",
        available = available,
        reserved = reserved,
        total = total
    })
end

local from_status = redis.call('HGET', from_key, 'status')
if from_status == 'CONFIRMED' then
    -- Redis만 확정되고 DB에는 RESERVED로 남았던 예약이다. 확정하면서 뺀 수량을 새 예약 몫으로 다시 잡는다.
    reserved = redis.call('HINCRBY', key, 'reserved', quantity)
elseif from_status ~= 'RESERVED' then
    return cjson.encode({
        status = "ERROR",
        code = "RESERVATION_NOT_RESERVED",
        message = "Reservation to hand over is not in RESERVED or CONFIRMED status"
    })
end

redis.call('HSET', from_key, 'status', 'CANCELLED')
redis.call('HSET', to_key, 'product_id', key)
redis.call('HSET', to_key, 'quantity', quantity)
redis.call('HSET', to_key, 'status', 'RESERVED')
redis.call('HSET', to_key, 'created_at', now)

return cjson.encode({
    status = "SUCCESS",
    code = "HANDED_OVER",
    message = "Reservation handed over successfully",
    available = available,
    reserved = reserved,
    total = total
})
