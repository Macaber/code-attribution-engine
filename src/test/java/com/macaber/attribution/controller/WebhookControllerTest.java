package com.macaber.attribution.controller;

import com.macaber.attribution.core.queue.QueueProducer;
import com.macaber.attribution.dto.DoMergePayload;
import com.macaber.attribution.dto.MergeFileDetail;
import com.macaber.attribution.service.WebhookIngestionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(WebhookController.class)
class WebhookControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private WebhookIngestionService ingestionService;

    @MockBean
    private QueueProducer queueProducer;

    @Autowired
    private ObjectMapper objectMapper;

    private DoMergePayload createPayload(String mergeId) throws Exception {
        MergeFileDetail file = new MergeFileDetail();
        file.setPath("src/App.java");
        file.setCode("public class App {}");
        file.setDiff("@@ -0,0 +1 @@\n+public class App {}");

        DoMergePayload payload = new DoMergePayload();
        payload.setMergeId(mergeId);
        payload.setSysCode("SYS1");
        payload.setRepoName("backend");
        payload.setOa("alice");
        payload.setTitle("Add App");
        payload.setSource("feature");
        payload.setTarget("main");
        payload.setDetail(objectMapper.writeValueAsString(List.of(file)));
        return payload;
    }

    @Test
    void testDoMerge_Accepted_ReturnsGenerationAndJobId() throws Exception {
        when(ingestionService.ingest(any(), anyList())).thenReturn(
                new WebhookIngestionService.IngestResult(
                        WebhookIngestionService.Outcome.ACCEPTED, 42L, 1, "job-uuid", 1));

        mockMvc.perform(post("/api/coding/doMerge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createPayload("mr-1001"))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("accepted"))
                .andExpect(jsonPath("$.mergeId").value("mr-1001"))
                .andExpect(jsonPath("$.generation").value(1))
                .andExpect(jsonPath("$.jobId").value("job-uuid"));

        verify(queueProducer, times(1)).signalWakeup();
    }

    @Test
    void testDoMerge_DuplicateDelivery_NoDuplicateJob() throws Exception {
        when(ingestionService.ingest(any(), anyList())).thenReturn(
                new WebhookIngestionService.IngestResult(
                        WebhookIngestionService.Outcome.DUPLICATE, 42L, 3, null, 1));

        mockMvc.perform(post("/api/coding/doMerge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createPayload("mr-1002"))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("duplicate"))
                .andExpect(jsonPath("$.generation").value(3));
    }

    @Test
    void testDoMerge_Skipped_NoDiffs() throws Exception {
        when(ingestionService.ingest(any(), anyList())).thenReturn(
                new WebhookIngestionService.IngestResult(
                        WebhookIngestionService.Outcome.SKIPPED, 42L, 2, null, 0));

        mockMvc.perform(post("/api/coding/doMerge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createPayload("mr-1003"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("skipped"));
    }

    @Test
    void testDoMerge_MissingFields_BadRequest() throws Exception {
        DoMergePayload payload = new DoMergePayload();
        payload.setMergeId("mr-x");

        mockMvc.perform(post("/api/coding/doMerge")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(ingestionService);
    }
}
