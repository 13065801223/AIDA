package com.aida.run;

import com.aida.common.Ulid;
import com.aida.run.entity.AgentRunEntity;
import com.aida.run.entity.RunEventEntity;
import com.aida.run.mapper.AgentRunMapper;
import com.aida.run.mapper.RunEventMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * run 相关的持久化门面。
 *
 * <p>M0 的定位：落库是"尽力而为"——数据库抖动不应拖垮 SSE 回显链路，
 * 因此所有写操作失败只告警，不抛出；读操作失败返回空集合。</p>
 */
@Repository
public class RunRepository {

    private static final Logger log = LoggerFactory.getLogger(RunRepository.class);

    private final AgentRunMapper agentRunMapper;
    private final RunEventMapper runEventMapper;
    private final ObjectMapper objectMapper;

    public RunRepository(AgentRunMapper agentRunMapper, RunEventMapper runEventMapper, ObjectMapper objectMapper) {
        this.agentRunMapper = agentRunMapper;
        this.runEventMapper = runEventMapper;
        this.objectMapper = objectMapper;
    }

    public void createRun(String runId, String entry, String model, String traceId, String userId) {
        try {
            AgentRunEntity entity = new AgentRunEntity();
            entity.setId(runId);
            entity.setEntry(entry);
            entity.setModel(model);
            entity.setStatus("RUNNING");
            entity.setSteps(0);
            entity.setTraceId(traceId);
            entity.setUserId(userId);
            entity.setStartedAt(utcNow());
            entity.setCreatedAt(utcNow());
            agentRunMapper.insert(entity);
        } catch (Exception ex) {
            log.warn("agent_run 写入失败（不影响 SSE 链路）：runId={}, err={}", runId, ex.toString());
            log.debug("agent_run 写入失败详情", ex);
        }
    }

    public void appendEvent(String runId, RunEvent event) {
        try {
            RunEventEntity entity = new RunEventEntity();
            entity.setId(Ulid.next());
            entity.setRunId(runId);
            entity.setSeq(event.seq());
            entity.setType(event.type());
            entity.setPayload(objectMapper.writeValueAsString(event.data()));
            entity.setCreatedAt(utcNow());
            runEventMapper.insert(entity);
        } catch (Exception ex) {
            log.warn("run_event 写入失败（不影响 SSE 链路）：runId={}, seq={}, err={}",
                    runId, event.seq(), ex.toString());
            log.debug("run_event 写入失败详情", ex);
        }
    }

    public void finishRun(String runId, String status, int steps, String errorCode, String errorMsg) {
        try {
            AgentRunEntity entity = new AgentRunEntity();
            entity.setId(runId);
            entity.setStatus(status);
            entity.setSteps(steps);
            entity.setErrorCode(errorCode);
            entity.setErrorMsg(errorMsg);
            entity.setEndedAt(utcNow());
            agentRunMapper.updateById(entity);
        } catch (Exception ex) {
            log.warn("agent_run 收尾失败：runId={}, err={}", runId, ex.toString());
            log.debug("agent_run 收尾失败详情", ex);
        }
    }

    /**
     * 从库里补历史事件（进程重启或内存已被清理时使用）。
     * SQL 只用标准子集：WHERE run_id = ? AND seq &gt; ? ORDER BY seq，兼容 MySQL/SQLite。
     */
    public List<RunEvent> loadEvents(String runId, long afterSeq) {
        try {
            List<RunEventEntity> rows = runEventMapper.selectList(
                    Wrappers.<RunEventEntity>lambdaQuery()
                            .eq(RunEventEntity::getRunId, runId)
                            .gt(RunEventEntity::getSeq, afterSeq)
                            .orderByAsc(RunEventEntity::getSeq));
            return rows.stream().map(this::toEvent).toList();
        } catch (Exception ex) {
            log.warn("run_event 查询失败：runId={}, err={}", runId, ex.toString());
            log.debug("run_event 查询失败详情", ex);
            return List.of();
        }
    }

    public boolean exists(String runId) {
        try {
            return agentRunMapper.selectById(runId) != null;
        } catch (Exception ex) {
            return false;
        }
    }

    private RunEvent toEvent(RunEventEntity row) {
        Map<String, Object> data;
        try {
            data = objectMapper.readValue(row.getPayload(), new TypeReference<>() {
            });
        } catch (Exception ex) {
            data = Map.of("raw", row.getPayload() == null ? "" : row.getPayload());
        }
        return new RunEvent(row.getSeq() == null ? 0L : row.getSeq(), row.getType(), data);
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
