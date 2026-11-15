package com.aida.run;

import com.aida.run.entity.RunEventEntity;
import com.aida.run.mapper.RunEventMapper;
import com.aida.run.service.RunEventWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * run_event 落库与补发单测（SPEC §5.2 断线续传）。
 *
 * <p>两个容易回归的点：</p>
 * <ol>
 *   <li><b>seq 不能丢</b>：合并写入只能合"事务"，不能合"编号"，否则客户端
 *       带 {@code lastEventId} 重连会漏掉一段增量文本；</li>
 *   <li><b>补发必须严格大于游标</b>：{@code lastEventId=5} 时第一条必须是 6，
 *       不能重发 5（前端会把同一段文本渲染两遍）。</li>
 * </ol>
 */
class RunEventReplayTest {

    private RunEventMapper mapper;
    private RunEventWriter writer;

    @BeforeEach
    void setUp() {
        mapper = Mockito.mock(RunEventMapper.class);
        writer = new RunEventWriter(mapper, new ObjectMapper());
    }

    @Test
    @DisplayName("合并写入：三条事件一次刷盘，seq 原样保留")
    void flushKeepsSequence() {
        writer.append("rn_1", new RunEvent(1, "run.started", Map.of("runId", "rn_1")));
        writer.append("rn_1", new RunEvent(2, "message.delta", Map.of("delta", "你")));
        writer.append("rn_1", new RunEvent(3, "message.delta", Map.of("delta", "好")));

        writer.flushRun("rn_1");

        ArgumentCaptor<RunEventEntity> captor = ArgumentCaptor.forClass(RunEventEntity.class);
        verify(mapper, times(3)).insert(captor.capture());
        List<RunEventEntity> rows = captor.getAllValues();
        assertThat(rows).extracting(RunEventEntity::getSeq).containsExactly(1L, 2L, 3L);
        assertThat(rows).extracting(RunEventEntity::getType)
                .containsExactly("run.started", "message.delta", "message.delta");
        assertThat(rows.get(0).getPayload()).contains("\"runId\":\"rn_1\"");
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getId()).hasSize(26);
            assertThat(row.getCreatedAt()).isNotNull();
        });
    }

    @Test
    @DisplayName("刷盘后再刷不会重复写")
    void flushIsIdempotentForDrainedBuffer() {
        writer.append("rn_2", new RunEvent(1, "run.started", Map.of()));
        writer.flushRun("rn_2");
        writer.flushRun("rn_2");
        verify(mapper, times(1)).insert(any(RunEventEntity.class));
    }

    @Test
    @DisplayName("补发：lastEventId=5 时返回 6..10，且按 seq 升序")
    void replayReturnsEventsAfterCursor() {
        when(mapper.selectList(any())).thenReturn(List.of(
                row(6, "message.delta", "{\"delta\":\"a\"}"),
                row(7, "tool.start", "{\"toolCallId\":\"c1\"}"),
                row(8, "tool.output", "{\"ok\":true}"),
                row(9, "message.delta", "{\"delta\":\"b\"}"),
                row(10, "run.completed", "{\"durationMs\":12}")
        ));

        List<RunEvent> events = writer.loadAfter("rn_3", 5, 100);

        assertThat(events).extracting(RunEvent::seq).containsExactly(6L, 7L, 8L, 9L, 10L);
        assertThat(events.get(0).data()).containsEntry("delta", "a");
        assertThat(events.get(0).type()).isEqualTo("message.delta");
    }

    @Test
    @DisplayName("补发：没有新事件时返回空集合（run 已结束的常态）")
    void replayEmptyWhenAtHead() {
        when(mapper.selectList(any())).thenReturn(List.of());
        assertThat(writer.loadAfter("rn_4", 99, 100)).isEmpty();
    }

    @Test
    @DisplayName("payload 不是合法 JSON 时降级为 raw，不让补发整体失败")
    void brokenPayloadFallsBackToRaw() {
        when(mapper.selectList(any())).thenReturn(List.of(row(1, "message.delta", "not-json{")));
        List<RunEvent> events = writer.loadAfter("rn_5", 0, 10);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).data()).containsKey("raw");
    }

    private static RunEventEntity row(long seq, String type, String payload) {
        RunEventEntity entity = new RunEventEntity();
        entity.setId("row" + seq);
        entity.setRunId("rn");
        entity.setSeq(seq);
        entity.setType(type);
        entity.setPayload(payload);
        return entity;
    }
}
