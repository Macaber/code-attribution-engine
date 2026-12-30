package com.macaber.attribution.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.macaber.attribution.entity.AttributionChunkDetail;
import com.macaber.attribution.entity.AttributionReports;

import java.util.List;

public interface AttributionReportsService extends IService<AttributionReports> {

    /**
     * Atomically save/update report summary, clear old chunk details and
     * batch insert new chunk details.
     */
    void saveReportWithChunkDetails(AttributionReports report, List<AttributionChunkDetail> chunkDetails);

    /**
     * Generation-guarded variant: writes only when the report is still at
     * {@code generation}. A stale job (superseded by a newer webhook or
     * recalculation) must not overwrite newer results.
     *
     * @return true when the results were applied, false when discarded as stale
     */
    boolean saveReportWithChunkDetails(AttributionReports report,
                                       List<AttributionChunkDetail> chunkDetails,
                                       Integer generation);
}
