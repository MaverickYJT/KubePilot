CREATE TABLE IF NOT EXISTS operation_audits (
    id SERIAL PRIMARY KEY,
    action VARCHAR(32) NOT NULL,
    resource_type VARCHAR(64) NOT NULL DEFAULT 'deployment',
    resource_name VARCHAR(253) NOT NULL,
    namespace VARCHAR(63) NOT NULL,
    operator VARCHAR(255) NOT NULL,
    status VARCHAR(16) NOT NULL,
    request_data JSONB NOT NULL,
    error_message VARCHAR(512),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    error_type VARCHAR(128),
    finished_at TIMESTAMPTZ,
    request_id VARCHAR(128),
    request_fingerprint VARCHAR(64),
    result_data JSONB,
    CONSTRAINT uq_operation_audits_request_id UNIQUE (request_id)
);
