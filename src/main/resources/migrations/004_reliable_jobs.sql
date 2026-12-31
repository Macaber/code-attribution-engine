-- ============================================================
-- Code Attribution Engine — Migration 004
-- Reliable job delivery (transactional outbox) + report state
-- Run once against existing databases. Fresh installs apply
-- 001..004 in filename order.
-- ============================================================

ALTER TABLE attribution_reports
  ADD COLUMN status VARCHAR(32) NOT NULL DEFAULT 'pending'
    COMMENT 'pending/running/succeeded/failed/skipped' AFTER elapsed_ms,
  ADD COLUMN generation INT NOT NULL DEFAULT 0
    COMMENT '输入版本号, 仅当前 generation 的任务可写结果' AFTER status,
  ADD COLUMN payload_hash VARCHAR(64) NULL
    COMMENT '最近一次接受的 webhook payload SHA-256, 幂等判断' AFTER generation,
  ADD COLUMN updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
    AFTER created_at;

-- Existing reports already have results; do not leave them looking pending.
UPDATE attribution_reports SET status = 'succeeded' WHERE analyzed_lines > 0 OR elapsed_ms > 0;

CREATE TABLE IF NOT EXISTS attribution_jobs (
  id              BIGINT AUTO_INCREMENT PRIMARY KEY,
  job_id          VARCHAR(64)  NOT NULL COMMENT '任务 UUID',
  report_id       BIGINT       NOT NULL COMMENT '关联报告 ID',
  merge_id        VARCHAR(128) NOT NULL,
  sys_code        VARCHAR(64)  NOT NULL DEFAULT '',
  generation      INT          NOT NULL DEFAULT 0 COMMENT '所属报告 generation',
  idempotency_key VARCHAR(191) NOT NULL COMMENT '幂等键, 唯一',
  payload_json    LONGTEXT     NOT NULL COMMENT 'AttributionJobData JSON',
  status          VARCHAR(32)  NOT NULL DEFAULT 'pending'
                  COMMENT 'pending/running/succeeded/dead/superseded',
  attempt_count   INT          NOT NULL DEFAULT 0,
  max_attempts    INT          NOT NULL DEFAULT 5,
  next_retry_at   TIMESTAMP    NULL COMMENT '下次可领取时间 (退避)',
  lease_until     TIMESTAMP    NULL COMMENT '租约到期时间, 过期可被重新领取',
  leased_by       VARCHAR(128) NULL COMMENT '领取者实例标识',
  last_error      TEXT         NULL,
  created_at      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
  updated_at      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_job_id (job_id),
  UNIQUE KEY uk_idempotency_key (idempotency_key),
  INDEX idx_claimable (status, next_retry_at, id),
  INDEX idx_report_generation (report_id, generation),
  CONSTRAINT fk_job_report FOREIGN KEY (report_id) REFERENCES attribution_reports(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
