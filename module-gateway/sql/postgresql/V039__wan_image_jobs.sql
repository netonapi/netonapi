-- Reuse the original media task identity, lease and settlement constraints.
ALTER TABLE gateway_video_jobs ADD COLUMN image_result TEXT;
ALTER TABLE gateway_video_jobs ADD COLUMN result_expires_at BIGINT;
CREATE INDEX gateway_image_results_expiry ON gateway_video_jobs(result_expires_at) WHERE image_result IS NOT NULL;
