package com.macaber.attribution.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.macaber.attribution.dao.AttributionReportsMapper;
import com.macaber.attribution.entity.AttributionChunkDetail;
import com.macaber.attribution.entity.AttributionReports;
import com.macaber.attribution.service.AttributionChunkDetailService;
import com.macaber.attribution.service.AttributionReportsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class AttributionReportsServiceImpl extends ServiceImpl<AttributionReportsMapper, AttributionReports> implements AttributionReportsService {

    private final AttributionChunkDetailService chunkDetailService;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveReportWithChunkDetails(AttributionReports report, List<AttributionChunkDetail> chunkDetails) {
        saveReportWithChunkDetails(report, chunkDetails, report.getGeneration());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean saveReportWithChunkDetails(AttributionReports report,
                                              List<AttributionChunkDetail> chunkDetails,
                                              Integer generation) {
        if (report.getId() != null && generation != null) {
            // Row lock + generation check inside the transaction: concurrent
            // saves for the same report serialize here, and a stale
            // generation loses instead of overwriting newer results.
            AttributionReports current = baseMapper.selectByIdForUpdate(report.getId());
            if (current == null) {
                log.warn("[Report] Report {} disappeared before save, discarding results", report.getId());
                return false;
            }
            int currentGeneration = current.getGeneration() != null ? current.getGeneration() : 0;
            if (currentGeneration != generation) {
                log.warn("[Report] Discarding stale results for report {}: job generation {} != current {}",
                        report.getId(), generation, currentGeneration);
                return false;
            }
            // Preserve identity fields from the locked row.
            report.setCreatedAt(current.getCreatedAt());
            report.setPayloadHash(current.getPayloadHash());
            report.setGeneration(currentGeneration);
        }

        report.setStatus("succeeded");
        report.setUpdatedAt(LocalDateTime.now());
        if (report.getId() == null) {
            save(report);
        } else {
            updateById(report);
        }

        if (report.getId() != null) {
            chunkDetailService.remove(new LambdaQueryWrapper<AttributionChunkDetail>()
                    .eq(AttributionChunkDetail::getReportId, report.getId()));
        }

        if (chunkDetails != null && !chunkDetails.isEmpty()) {
            for (AttributionChunkDetail detail : chunkDetails) {
                detail.setReportId(report.getId());
            }
            chunkDetailService.saveBatch(chunkDetails);
        }
        return true;
    }
}
