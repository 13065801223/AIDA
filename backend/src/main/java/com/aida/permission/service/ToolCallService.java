package com.aida.permission.service;

import com.aida.common.Ulid;
import com.aida.permission.store.ToolCallEntity;
import com.aida.permission.store.ToolCallMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

/**
 * 工具调用证据写入。
 *
 * <p>幂等键是 {@code tool_call_id} 唯一索引：agent 在 resume 时会重放同一个调用
 * （LangGraph 的节点重跑语义），这里必须"更新而不是再插一行"，否则审批恢复一次
 * 就多一条证据。</p>
 */
@Service
public class ToolCallService {

    private static final Logger log = LoggerFactory.getLogger(ToolCallService.class);

    private final ToolCallMapper mapper;
    private final ObjectMapper objectMapper;

    public ToolCallService(ToolCallMapper mapper, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
    }

    public void recordDecision(String runId, String toolCallId, String toolName,
                              Map<String, Object> input, String level, String reason) {
        ToolCallEntity existing = findByCallId(toolCallId);
        String inputJson = toJson(input);
        if (existing != null) {
            existing.setLevel(level);
            existing.setInput(inputJson);
            mapper.updateById(existing);
            return;
        }
        ToolCallEntity entity = new ToolCallEntity();
        entity.setId(Ulid.next());
        entity.setRunId(runId);
        entity.setToolCallId(toolCallId);
        entity.setToolName(toolName);
        entity.setInput(inputJson);
        entity.setLevel(level);
        entity.setDecision(null);
        entity.setStatus("PENDING");
        entity.setDurationMs(0L);
        entity.setError(trim(reason, 1000));
        entity.setCreatedAt(now());
        mapper.insert(entity);
    }

    public void markDecision(String toolCallId, String decision, String decisionBy) {
        ToolCallEntity entity = findByCallId(toolCallId);
        if (entity == null) {
            log.warn("标记决策时找不到工具调用：{}", toolCallId);
            return;
        }
        entity.setDecision(decision);
        entity.setDecisionBy(decisionBy);
        mapper.updateById(entity);
    }

    /**
     * 记录工具返回的内容（预览，非全量）。
     *
     * <p>以前只写"决策"不写"结果"，`tool_call` 表里 status 永远是 PENDING、
     * duration_ms 恒为 0、output 为空——排查"这个工具到底做了什么"只能翻日志。</p>
     */
    public void recordOutput(String toolCallId, String output) {
        update(toolCallId, entity -> entity.setOutput(trim(output, 8000)));
    }

    /** run 收到 tool.end 时回写终态；失败不能影响事件转发。 */
    public void finish(String toolCallId, String status, Long durationMs, String error) {
        update(toolCallId, entity -> {
            if (status != null && !status.isBlank()) {
                entity.setStatus(status);
            }
            if (durationMs != null && durationMs >= 0) {
                entity.setDurationMs(durationMs);
            }
            if (error != null && !error.isBlank()) {
                entity.setError(trim(error, 1000));
            }
        });
    }

    private void update(String toolCallId, java.util.function.Consumer<ToolCallEntity> mutator) {
        try {
            ToolCallEntity entity = findByCallId(toolCallId);
            if (entity == null) {
                return;
            }
            mutator.accept(entity);
            mapper.updateById(entity);
        } catch (Exception ex) {
            log.warn("回写工具调用失败：toolCallId={} err={}", toolCallId, ex.toString());
        }
    }

    public ToolCallEntity findByCallId(String toolCallId) {
        return mapper.selectOne(Wrappers.<ToolCallEntity>lambdaQuery()
                .eq(ToolCallEntity::getToolCallId, toolCallId)
                .last("LIMIT 1"));
    }

    private String toJson(Map<String, Object> input) {
        try {
            return objectMapper.writeValueAsString(input == null ? Map.of() : input);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private String trim(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
