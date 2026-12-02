ALTER TABLE bookings ADD COLUMN response_deadline_at TIMESTAMP(6) NULL;
ALTER TABLE bookings ADD COLUMN payment_deadline_at TIMESTAMP(6) NULL;
CREATE INDEX idx_bookings_response_deadline ON bookings (status, response_deadline_at);
CREATE INDEX idx_bookings_payment_deadline ON bookings (status, payment_deadline_at);
