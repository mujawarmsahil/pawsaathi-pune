-- Bookings created before V13 have no deadlines, and the expiry sweep only considers rows that
-- have one, so they would stay REQUESTED or PENDING_PAYMENT forever. Give them the same windows
-- that new bookings get, measured from the last time they changed.
-- "updated_at = updated_at" keeps the original value: without it, ON UPDATE CURRENT_TIMESTAMP
-- would stamp every backfilled row with the migration time.
UPDATE bookings
SET payment_deadline_at = DATE_ADD(updated_at, INTERVAL 15 MINUTE),
    updated_at = updated_at
WHERE status = 'PENDING_PAYMENT' AND payment_deadline_at IS NULL;

UPDATE bookings
SET response_deadline_at = DATE_ADD(created_at, INTERVAL 2 HOUR),
    updated_at = updated_at
WHERE status = 'REQUESTED' AND response_deadline_at IS NULL;
