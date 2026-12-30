package com.macaber.attribution.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.macaber.attribution.entity.AttributionReports;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AttributionReportsMapper extends BaseMapper<AttributionReports> {

    /** Row lock for serializing concurrent webhook/recalculate/save for one report. */
    @Select("SELECT * FROM attribution_reports WHERE id = #{id} FOR UPDATE")
    AttributionReports selectByIdForUpdate(@Param("id") Long id);

    @Select("SELECT * FROM attribution_reports WHERE sys_code = #{sysCode} AND merge_id = #{mergeId} FOR UPDATE")
    AttributionReports selectBySysCodeMergeIdForUpdate(@Param("sysCode") String sysCode,
                                                      @Param("mergeId") String mergeId);
}
