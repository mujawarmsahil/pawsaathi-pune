-- Bookings created before V13 have no deadlines, and the expiry sweep only considers rows that
-- have one, so they would stay REQUESTED or PENDING_PAYMENT forever. Give them the same windows
-- that new bookings get, measured from the last time they changed.
UPDATE bookings
SET payment_deadline_at = DATE_ADD(updated_at, INTERVAL 15 MINUTE)
WHERE status = 'PENDING_PAYMENT' AND payment_deadline_at IS NULL;

UPDATE bookings
SET response_deadline_at = DATE_ADD(created_at, INTERVAL 2 HOUR)
WHERE status = 'REQUESTED' AND response_deadline_at IS NULL;
