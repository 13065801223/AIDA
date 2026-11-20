package com.aida.permission.service;

import com.aida.permission.store.ToolCallEntity;
import com.aida.permission.store.ToolCallMapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * tool_call 终态回写：execution 结束后 status/duration/output 必须落库。
 *
 * <p>之前只写决策，表里所有行永远 PENDING、duration_ms=0、output 为空，
 * 排查"这个工具做了什么"只能翻日志。</p>
 */
class ToolCallServiceTest {

    @SuppressWarnings("unchecked")
    private ToolCallMapper mapperReturning(ToolCallEntity row) {
        ToolCallMapper mapper = mock(ToolCallMapper.class);
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(row);
        return mapper;
    }

    @Test
    @DisplayName("recordOutput + finish 把输出、状态、耗时写回同一行")
    void writesOutputAndTerminalState() {
        ToolCallEntity row = new ToolCallEntity();
        row.setId("01TEST");
        row.setToolCallId("call_1");
        row.setStatus("PENDING");
        row.setDurationMs(0L);
        ToolCallMapper mapper = mapperReturning(row);
        ToolCallService service = new ToolCallService(mapper, new ObjectMapper());

        service.recordOutput("call_1", "已写入 3599 字符");
        service.finish("call_1", "OK", 123L, "");

        ArgumentCaptor<ToolCallEntity> captor = ArgumentCaptor.forClass(ToolCallEntity.class);
        verify(mapper, times(2)).updateById(captor.capture());
        ToolCallEntity last = captor.getValue();

        assertThat(last.getOutput()).isEqualTo("已写入 3599 字符");
        assertThat(last.getStatus()).isEqualTo("OK");
        assertThat(last.getDurationMs()).isEqualTo(123L);
    }

    @Test
    @DisplayName("DENIED 的原因写进 error；找不到行不抛异常")
    void deniedReasonAndMissingRow() {
        ToolCallEntity row = new ToolCallEntity();
        row.setId("01TEST2");
        row.setToolCallId("call_2");
        row.setStatus("PENDING");
        ToolCallMapper mapper = mapperReturning(row);
        ToolCallService service = new ToolCallService(mapper, new ObjectMapper());

        service.finish("call_2", "DENIED", 0L, "用户拒绝");

        ArgumentCaptor<ToolCallEntity> captor = ArgumentCaptor.forClass(ToolCallEntity.class);
        verify(mapper).updateById(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("DENIED");
        assertThat(captor.getValue().getError()).isEqualTo("用户拒绝");

        ToolCallMapper empty = mapperReturning(null);
        new ToolCallService(empty, new ObjectMapper()).finish("missing", "OK", 1L, "");
    }
}
