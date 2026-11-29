package com.aida.knowledge;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.knowledge.service.CompactionEventService;
import com.aida.knowledge.store.CompactionEventEntity;
import com.aida.knowledge.store.CompactionEventMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 压缩事件的结构化落库与回看（M5-P3）。
 *
 * <p>"压缩可观测"最容易做成"记了个数字"。这里逐字段断言：层数、丢弃条数、
 * token 前后、触发原因、任务卡快照都要真的落到行上——少一个，界面就只能显示
 * "压缩了 1 次"，用户仍然不知道为什么。</p>
 */
class CompactionEventServiceTest {

    private CompactionEventMapper mapper;
    private CompactionEventService service;

    @BeforeEach
    void setUp() {
        mapper = mock(CompactionEventMapper.class);
        service = new CompactionEventService(mapper, new ObjectMapper());
    }

    @Test
    @DisplayName("agent 事件 → 一行结构化记录（含任务卡快照与丢弃摘要）")
    void recordMapsEveryField() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("layer", 4);
        data.put("trigger", "TOKEN_RATIO");
        data.put("beforeMessages", 41);
        data.put("afterMessages", 1);
        data.put("droppedMessages", 40);
        data.put("tokensBefore", 42000);
        data.put("tokensAfter", 900);
        data.put("windowTokens", 65536);
        data.put("transcriptPath", "D:/aida/transcripts/t.jsonl");
        data.put("dropped", List.of(Map.of("role", "assistant", "preview", "第一段")));
        data.put("taskCard", Map.of("goal", "整理日报", "constraints", List.of("不要改仓库")));

        service.record("run-1", "session-1", "user-1", data);

        ArgumentCaptor<CompactionEventEntity> captor = ArgumentCaptor.forClass(CompactionEventEntity.class);
        verify(mapper).insert(captor.capture());
        CompactionEventEntity row = captor.getValue();

        assertThat(row.getId()).hasSize(26);
        assertThat(row.getUserId()).isEqualTo("user-1");
        assertThat(row.getSessionId()).isEqualTo("session-1");
        assertThat(row.getRunId()).isEqualTo("run-1");
        assertThat(row.getLayer()).isEqualTo(4);
        assertThat(row.getTriggerReason()).isEqualTo("TOKEN_RATIO");
        assertThat(row.getBeforeMessages()).isEqualTo(41);
        assertThat(row.getAfterMessages()).isEqualTo(1);
        assertThat(row.getDroppedMessages()).isEqualTo(40);
        assertThat(row.getTokensBefore()).isEqualTo(42000);
        assertThat(row.getTokensAfter()).isEqualTo(900);
        assertThat(row.getWindowTokens()).isEqualTo(65536);
        assertThat(row.getTranscriptPath()).contains("t.jsonl");
        assertThat(row.getDroppedJson()).contains("第一段");
        assertThat(row.getTaskCard()).contains("不要改仓库");
    }

    @Test
    @DisplayName("列表视图给出人类可读层名与前后对照数据")
    void listViewIsReadable() {
        CompactionEventEntity row = new CompactionEventEntity();
        row.setId("c1");
        row.setSessionId("s1");
        row.setRunId("r1");
        row.setLayer(2);
        row.setTriggerReason("CALL_BUDGET");
        row.setBeforeMessages(61);
        row.setAfterMessages(50);
        row.setDroppedMessages(11);
        row.setTokensBefore(24000);
        row.setTokensAfter(20000);
        row.setWindowTokens(65536);
        when(mapper.selectList(any())).thenReturn(List.of(row));

        List<Map<String, Object>> views = service.list("user-1", null, 50, 0);

        assertThat(views).hasSize(1);
        Map<String, Object> view = views.get(0);
        assertThat(view.get("layerName")).isEqualTo("中段归档");
        assertThat(view.get("beforeMessages")).isEqualTo(61);
        assertThat(view.get("afterMessages")).isEqualTo(50);
        // 列表不带丢弃明细（体积控制），详情才带
        assertThat(view).doesNotContainKey("dropped");
    }

    @Test
    @DisplayName("详情解析丢弃摘要与任务卡 JSON")
    void detailParsesJson() {
        CompactionEventEntity row = new CompactionEventEntity();
        row.setId("c1");
        row.setUserId("user-1");
        row.setLayer(4);
        row.setDroppedJson("[{\"role\":\"assistant\",\"preview\":\"x\"}]");
        row.setTaskCard("{\"goal\":\"g\",\"constraints\":[\"c\"]}");
        when(mapper.selectById("c1")).thenReturn(row);

        Map<String, Object> detail = service.get("user-1", "c1");

        assertThat(detail.get("dropped")).isInstanceOf(List.class);
        assertThat(detail.get("taskCard")).isInstanceOf(Map.class);
        assertThat(detail.get("layerName")).isEqualTo("模型总结");
    }

    @Test
    @DisplayName("跨用户看别人的压缩记录 → 403")
    void crossUserForbidden() {
        CompactionEventEntity row = new CompactionEventEntity();
        row.setId("c1");
        row.setUserId("user-1");
        when(mapper.selectById("c1")).thenReturn(row);

        assertThatThrownBy(() -> service.get("user-2", "c1"))
                .isInstanceOf(BizException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.FORBIDDEN);
    }
}
