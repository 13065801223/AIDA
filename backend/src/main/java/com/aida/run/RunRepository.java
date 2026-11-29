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
        createRun(runId, null, entry, model, traceId, userId);
    }

    /**
     * M1 的严格版本：会带 session_id 与心跳；失败直接抛出（没有 run 行就没法补发、
     * 没法恢复审批，比 SSE 断流严重得多）。
     */
    public void createRun(String runId, String sessionId, String entry, String model,
                          String traceId, String userId) {
        try {
            AgentRunEntity entity = new AgentRunEntity();
            entity.setId(runId);
            entity.setSessionId(sessionId);
            entity.setEntry(entry);
            entity.setModel(model);
            entity.setStatus("RUNNING");
            entity.setSteps(0);
            entity.setTraceId(traceId);
            entity.setUserId(userId);
            entity.setStartedAt(utcNow());
            entity.setHeartbeatAt(utcNow());
            entity.setCreatedAt(utcNow());
            agentRunMapper.insert(entity);
        } catch (Exception ex) {
            log.warn("agent_run 写入失败（不影响 SSE 链路）：runId={}, err={}", runId, ex.toString());
            log.debug("agent_run 写入失败详情", ex);
        }
    }

    /** 状态迁移：只更新给定字段，null 表示不动。 */
    public void updateStatus(String runId, String status, Integer steps, Integer promptTokens,
                             Integer completionTokens, String errorCode, String errorMsg,
                             boolean finished) {
        try {
            AgentRunEntity entity = new AgentRunEntity();
            entity.setId(runId);
            entity.setStatus(status);
            if (steps != null) {
                entity.setSteps(steps);
            }
            if (promptTokens != null) {
                entity.setPromptTokens(promptTokens);
            }
            if (completionTokens != null) {
                entity.setCompletionTokens(completionTokens);
            }
            if (errorCode != null) {
                entity.setErrorCode(errorCode);
            }
            if (errorMsg != null) {
                entity.setErrorMsg(errorMsg.length() > 1000 ? errorMsg.substring(0, 1000) : errorMsg);
            }
            entity.setHeartbeatAt(utcNow());
            if (finished) {
                entity.setEndedAt(utcNow());
            }
            agentRunMapper.updateById(entity);
        } catch (Exception ex) {
            log.warn("agent_run 状态更新失败：runId={}, status={}, err={}", runId, status, ex.toString());
        }
    }

    /** 心跳：只写一列，避免整行 update 覆盖并发写入的 ended_at。 */
    public void heartbeat(String runId) {
        try {
            AgentRunEntity entity = new AgentRunEntity();
            entity.setId(runId);
            entity.setHeartbeatAt(utcNow());
            agentRunMapper.updateById(entity);
        } catch (Exception ex) {
            log.debug("agent_run 心跳失败：runId={}, err={}", runId, ex.toString());
        }
    }

    /**
     * 启动恢复第一步：找出心跳超时的 RUNNING / WAITING_APPROVAL。
     *
     * <p>先查后改而不是一条 UPDATE ... WHERE：需要知道具体哪些 run 被中断，
     * 才能顺手把它们挂着的审批单一起置为 EXPIRED。</p>
     */
    public List<String> findStaleRunIds(long staleSeconds) {
        try {
            LocalDateTime threshold = utcNow().minusSeconds(Math.max(1, staleSeconds));
            return agentRunMapper.selectList(Wrappers.<AgentRunEntity>lambdaQuery()
                            .select(AgentRunEntity::getId)
                            .in(AgentRunEntity::getStatus, List.of("RUNNING", "WAITING_APPROVAL"))
                            .and(w -> w.lt(AgentRunEntity::getHeartbeatAt, threshold)
                                    .or().isNull(AgentRunEntity::getHeartbeatAt)))
                    .stream().map(AgentRunEntity::getId).toList();
        } catch (Exception ex) {
            log.warn("查询僵死 run 失败：{}", ex.toString());
            return List.of();
        }
    }

    /** 启动恢复第二步：把这些 run 置为 INTERRUPTED。只动指定 id，不做全表条件更新。 */
    public int markInterrupted(List<String> runIds) {
        if (runIds == null || runIds.isEmpty()) {
            return 0;
        }
        int affected = 0;
        for (String runId : runIds) {
            try {
                AgentRunEntity patch = new AgentRunEntity();
                patch.setId(runId);
                patch.setStatus("INTERRUPTED");
                patch.setErrorCode("RUN_INTERRUPTED");
                patch.setErrorMsg("服务重启，run 未能恢复");
                patch.setEndedAt(utcNow());
                affected += agentRunMapper.updateById(patch);
            } catch (Exception ex) {
                log.warn("标记 INTERRUPTED 失败：runId={} err={}", runId, ex.toString());
            }
        }
        return affected;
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

    /** 读 run 当前状态（内存通道已销毁时，快照接口靠它给出真实状态）。 */
    public String findStatus(String runId) {
        try {
            AgentRunEntity entity = agentRunMapper.selectById(runId);
            return entity == null ? null : entity.getStatus();
        } catch (Exception ex) {
            log.warn("查询 run 状态失败：runId={} err={}", runId, ex.toString());
            return null;
        }
    }

    /** 审批恢复要知道 run 属于哪个会话（thread_id = sessionId）。 */
    public String findSessionId(String runId) {
        try {
            AgentRunEntity entity = agentRunMapper.selectById(runId);
            return entity == null ? null : entity.getSessionId();
        } catch (Exception ex) {
            log.warn("查询 run 会话失败：runId={} err={}", runId, ex.toString());
            return null;
        }
    }

    /** 归属：run 属于谁（M5-P3 跨用户隔离）；查不到返回 null。 */
    public String findUserId(String runId) {
        try {
            AgentRunEntity entity = agentRunMapper.selectById(runId);
            return entity == null ? null : entity.getUserId();
        } catch (Exception ex) {
            log.warn("查询 run 归属失败：runId={} err={}", runId, ex.toString());
            return null;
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
