CREATE TABLE financial_idempotency (
    owner_id UUID NOT NULL REFERENCES auth_principals(id) ON DELETE CASCADE,
    operation VARCHAR(20) NOT NULL,
    key_hash VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    resource_id UUID NOT NULL,
    deleted BOOLEAN NOT NULL,
    expires_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    PRIMARY KEY (owner_id, operation, key_hash)
);

-- Keep the resource reference after a deletion to prevent a retry from recreating it.
CREATE INDEX ix_financial_idempotency_expiry ON financial_idempotency(expires_at);
