-- Each save creates an immutable company configuration, including disabled periods.
CREATE TABLE oa_attendance_range (
    company_id BIGINT UNSIGNED NOT NULL,
    revision INT NOT NULL,
    enabled TINYINT NOT NULL,
    effective_at DATETIME(6) NOT NULL,
    updated_by BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (company_id, revision),
    KEY idx_range_time (company_id, effective_at, revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE oa_attendance_site (
    company_id BIGINT UNSIGNED NOT NULL,
    revision INT NOT NULL,
    ordinal_no INT NOT NULL,
    site_name VARCHAR(64) NOT NULL,
    address VARCHAR(512) NOT NULL,
    latitude DECIMAL(11,8) NOT NULL,
    longitude DECIMAL(11,8) NOT NULL,
    radius_m INT NOT NULL,
    enabled TINYINT NOT NULL,
    PRIMARY KEY (company_id, revision, ordinal_no),
    FOREIGN KEY (company_id, revision) REFERENCES oa_attendance_range(company_id, revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE oa_attendance_punch
    ADD COLUMN range_status VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
    ADD COLUMN range_revision INT NULL,
    ADD COLUMN site_name VARCHAR(64) NULL,
    ADD COLUMN distance_m DOUBLE NULL,
    ADD COLUMN radius_m INT NULL,
    ADD COLUMN request_id VARCHAR(64) NULL,
    ADD UNIQUE KEY uk_punch_request (company_id, user_id, request_id);

ALTER TABLE oa_attendance_day_summary
    ADD COLUMN outside_count INT NOT NULL DEFAULT 0,
    ADD COLUMN unknown_count INT NULL COMMENT 'NULL means all legacy punches unclassified';
