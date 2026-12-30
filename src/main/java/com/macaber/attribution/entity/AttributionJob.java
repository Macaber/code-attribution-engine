package com.macaber.attribution.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Durable attribution job (transactional outbox row).
 *
 * The database is the source of truth for delivery: a job row is written in
 * the same transaction as the report/file details it refers to, workers
 * claim rows with a lease, and Redis is only a wakeup signal. A crashed
 * worker's job becomes claimable again when its lease expires; failures
 * retry with exponential backoff and eventually land in {@code dead}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("attribution_jobs")
public class AttributionJob {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_DEAD = "dead";
    public static final String STATUS_SUPERSEDED = "superseded";

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("job_id")
    private String jobId;

    @TableField("report_id")
    private Long reportId;

    @TableField("merge_id")
    private String mergeId;

    @TableField("sys_code")
    private String sysCode;

    /** Report generation this job belongs to; stale generations never write results. */
    @TableField("generation")
    private Integer generation;

    @TableField("idempotency_key")
    private String idempotencyKey;

    @TableField("payload_json")
    private String payloadJson;

    @TableField("status")
    private String status;

    @TableField("attempt_count")
    private Integer attemptCount;

    @TableField("max_attempts")
    private Integer maxAttempts;

    @TableField("next_retry_at")
    private LocalDateTime nextRetryAt;

    @TableField("lease_until")
    private LocalDateTime leaseUntil;

    @TableField("leased_by")
    private String leasedBy;

    @TableField("last_error")
    private String lastError;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
