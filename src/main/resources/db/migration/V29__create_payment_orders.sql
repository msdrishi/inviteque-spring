-- Every Razorpay order opened for an invite. invites.razorpay_order_id only remembers the latest one,
-- so a payment finished on an earlier order (or after the browser was closed) could be missed.
CREATE TABLE IF NOT EXISTS payment_orders (
    order_id VARCHAR(64) PRIMARY KEY,
    invite_id UUID NOT NULL REFERENCES invites(id) ON DELETE CASCADE,
    amount_paise BIGINT NOT NULL,
    wants_rsvp BOOLEAN NOT NULL DEFAULT FALSE,
    coupon_code VARCHAR(255),
    status VARCHAR(20) NOT NULL DEFAULT 'CREATED',
    payment_id VARCHAR(64),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_checked_at TIMESTAMP WITH TIME ZONE,
    paid_at TIMESTAMP WITH TIME ZONE
);
CREATE INDEX IF NOT EXISTS idx_payment_orders_invite ON payment_orders (invite_id);
CREATE INDEX IF NOT EXISTS idx_payment_orders_open ON payment_orders (status, expires_at);
