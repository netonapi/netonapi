-- Pricing mode is per public model. Existing image prices retain request/token semantics.
CREATE TABLE gateway_media_rates (
    model VARCHAR(128) PRIMARY KEY,
    unit VARCHAR(12) NOT NULL CHECK (unit IN ('IMAGE','SECOND','REQUEST','TOKEN')),
    sizes TEXT NOT NULL,
    updated_by BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
);
CREATE TABLE gateway_video_jobs (
    sid VARCHAR(32) PRIMARY KEY REFERENCES gateway_settlements(settlement_id),
    remote_id VARCHAR(256) NOT NULL,
    protocol VARCHAR(24) NOT NULL,
    parent_sid VARCHAR(32),
    channel_key_id BIGINT NOT NULL,
    origin_hash VARCHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL,
    progress INT,
    next_poll BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    UNIQUE(channel_key_id,origin_hash,remote_id)
);
CREATE INDEX gateway_video_jobs_due ON gateway_video_jobs(next_poll) WHERE state IN ('queued','in_progress');
CREATE INDEX gateway_media_history ON gateway_settlements(created_at DESC)
 WHERE endpoint IN ('/v1/videos','/v1/images/generations','/v1/images/edits');
