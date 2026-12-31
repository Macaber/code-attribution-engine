package com.macaber.attribution.service;

import com.macaber.attribution.dto.DoMergePayload;
import com.macaber.attribution.service.impl.AttributionJobServiceImpl;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AttributionJobServiceTest {

    @Test
    void backoffGrowsExponentiallyAndCaps() {
        AttributionJobServiceImpl service = new AttributionJobServiceImpl(null, null, null, null);
        // defaults: base 30s, cap 1800s
        assertEquals(30, service.backoffSeconds(1));
        assertEquals(60, service.backoffSeconds(2));
        assertEquals(120, service.backoffSeconds(3));
        assertEquals(240, service.backoffSeconds(4));
        assertEquals(1800, service.backoffSeconds(20));
    }

    @Test
    void payloadHashIsStableAndSensitiveToDetail() {
        DoMergePayload a = new DoMergePayload();
        a.setSysCode("SYS");
        a.setMergeId("mr-1");
        a.setRepoName("repo");
        a.setOa("alice");
        a.setDetail("[{\"path\":\"A.java\"}]");

        DoMergePayload same = new DoMergePayload();
        same.setSysCode("SYS");
        same.setMergeId("mr-1");
        same.setRepoName("repo");
        same.setOa("alice");
        same.setDetail("[{\"path\":\"A.java\"}]");

        DoMergePayload changed = new DoMergePayload();
        changed.setSysCode("SYS");
        changed.setMergeId("mr-1");
        changed.setRepoName("repo");
        changed.setOa("alice");
        changed.setDetail("[{\"path\":\"B.java\"}]");

        assertEquals(WebhookIngestionService.payloadHash(a),
                WebhookIngestionService.payloadHash(same));
        assertNotEquals(WebhookIngestionService.payloadHash(a),
                WebhookIngestionService.payloadHash(changed));
        assertEquals(64, WebhookIngestionService.payloadHash(a).length());
    }
}
