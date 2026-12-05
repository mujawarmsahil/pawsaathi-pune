-- Marks a refund retry that is talking to the provider, so two admin retries cannot run at once
-- while no database lock is held across the provider call. Nullable: null means no attempt.
ALTER TABLE refunds ADD COLUMN in_flight_since TIMESTAMP(6) NULL;
