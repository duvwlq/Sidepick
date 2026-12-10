CREATE TABLE analysis_requests (
    experience_id BIGINT NOT NULL PRIMARY KEY,
    status VARCHAR(16) NOT NULL,
    generation BIGINT NOT NULL DEFAULT 0,
    attempts INT NOT NULL DEFAULT 0,
    last_error_code VARCHAR(32) NULL,
    updated_at DATETIME(6) NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT fk_analysis_requests_experience
        FOREIGN KEY (experience_id) REFERENCES failure_experiences (id) ON DELETE CASCADE,
    INDEX idx_analysis_requests_status (status)
);
