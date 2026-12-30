package com.macaber.attribution.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.macaber.attribution.entity.AttributionJob;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface AttributionJobMapper extends BaseMapper<AttributionJob> {

    /**
     * IDs of jobs that may be claimed now: pending jobs whose retry time has
     * arrived, plus running jobs whose lease expired (crashed worker).
     * Claiming itself is a compare-and-swap update in the service layer.
     */
    @Select("SELECT id FROM attribution_jobs " +
            "WHERE (status = 'pending' AND (next_retry_at IS NULL OR next_retry_at <= #{now})) " +
            "   OR (status = 'running' AND lease_until IS NOT NULL AND lease_until <= #{now}) " +
            "ORDER BY COALESCE(next_retry_at, created_at), id " +
            "LIMIT #{limit}")
    List<Long> selectClaimableIds(@Param("now") LocalDateTime now, @Param("limit") int limit);
}
