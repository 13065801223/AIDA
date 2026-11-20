package com.aida.task.service;

import com.aida.agent.AgentClient;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import com.aida.task.store.BgTaskEntity;
import com.aida.task.store.BgTaskMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 后台命令的台账（M2 §3）。
 *
 * <p>真相在 agent 进程里（只有它持有 Popen），后端只做三件事：</p>
 * <ol>
 *   <li>run 里出现 {@code bg.start} 事件时登记一行，让前端即使刷新页面也能看到；</li>
 *   <li>列表查询前向 agent 拉一次实时状态，把库里的 RUNNING 更新掉；</li>
 *   <li>agent 重启后那些"库里还 RUNNING、但 agent 已经没有这个任务"的行标成
 *       INTERRUPTED——不这样做，用户会看到一个永远转圈的任务。</li>
 * </ol>
 */
@Service
public class BgTaskService {

    private static final Logger log = LoggerFactory.getLogger(BgTaskService.class);

    private final BgTaskMapper mapper;
    private final AgentClient agentClient;
    private final AidaProperties props;

    public BgTaskService(BgTaskMapper mapper, AgentClient agentClient, AidaProperties props) {
        this.mapper = mapper;
        this.agentClient = agentClient;
        this.props = props;
    }

    // ------------------------------------------------------------------ 登记

    /** 由 run 事件 {@code bg.start} 触发；重复事件按幂等处理（先查后写）。 */
    public void onStart(String runId, String sessionId, String userId, Map<String, Object> data) {
        String id = text(data.get("bgTaskId"));
        if (id.isBlank()) {
            return;
        }
        if (mapper.selectById(id) != null) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        BgTaskEntity entity = new BgTaskEntity();
        entity.setId(id.length() > 32 ? id.substring(0, 32) : id);
        entity.setRunId(runId);
        entity.setSessionId(sessionId);
        entity.setUserId(userId);
        entity.setCommand(trim(text(data.get("command")), 8000));
        entity.setStatus("RUNNING");
        entity.setLogPath(trim(text(data.get("logPath")), 500));
        entity.setStartedAt(now);
        entity.setHeartbeatAt(now);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        mapper.insert(entity);
        log.info("后台任务已登记：id={} run={} cmd={}", id, runId, trim(entity.getCommand(), 120));
    }

    // ------------------------------------------------------------------ 查询

    /**
     * 列表：先向 agent 同步一次实时状态，再返回库里的行。
     *
     * <p>agent 不可达时不报错——这正是"后端重启、agent 还在跑"的场景，
     * 用库里的旧状态 + INTERRUPTED 兜底比 500 有用得多。</p>
     */
    public List<Map<String, Object>> list(String runId, int limit) {
        refresh(runId);
        List<BgTaskEntity> rows = mapper.selectList(Wrappers.<BgTaskEntity>lambdaQuery()
                .eq(runId != null && !runId.isBlank(), BgTaskEntity::getRunId, runId)
                .orderByDesc(BgTaskEntity::getStartedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 200))));
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (BgTaskEntity row : rows) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", row.getId());
            view.put("runId", row.getRunId());
            view.put("sessionId", row.getSessionId());
            view.put("command", row.getCommand());
            view.put("status", row.getStatus());
            view.put("exitCode", row.getExitCode());
            view.put("startedAt", row.getStartedAt());
            view.put("endedAt", row.getEndedAt());
            view.put("preview", row.getPreview());
            items.add(view);
        }
        return items;
    }

    /** 输出：优先问 agent（完整日志窗口），失败退回库里保存的尾部。 */
    public Map<String, Object> output(String taskId, int maxChars, int offset) {
        Map<String, Object> live = agentClient.getBgOutput(taskId, maxChars, offset);
        if (!live.isEmpty()) {
            live.put("source", "agent");
            return live;
        }
        BgTaskEntity row = mapper.selectById(taskId);
        if (row == null) {
            throw new BizException(ErrorCode.TASK_NOT_FOUND);
        }
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("id", row.getId());
        fallback.put("status", row.getStatus());
        fallback.put("exitCode", row.getExitCode());
        fallback.put("text", row.getPreview() == null ? "" : row.getPreview());
        fallback.put("totalChars", row.getPreview() == null ? 0 : row.getPreview().length());
        fallback.put("offset", 0);
        fallback.put("truncated", false);
        fallback.put("source", "db");
        if ("RUNNING".equals(row.getStatus())) {
            // agent 里已经没有这个任务了：进程重启/被杀，输出到此为止
            markInterrupted(row, "agent 重启，后台任务已丢失");
            fallback.put("status", "INTERRUPTED");
        }
        return fallback;
    }

    // ------------------------------------------------------------------ 同步

    @SuppressWarnings("unchecked")
    private void refresh(String runId) {
        Map<String, Object> response = agentClient.getBgTasks(runId);
        Object raw = response.get("items");
        if (!(raw instanceof List<?> items)) {
            markStale();
            return;
        }
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> view)) {
                continue;
            }
            String id = text(view.get("id"));
            BgTaskEntity row = id.isBlank() ? null : mapper.selectById(id);
            if (row == null) {
                continue;
            }
            String status = text(view.get("status"));
            Integer exitCode = view.get("exitCode") instanceof Number number ? number.intValue() : null;
            BgTaskEntity patch = new BgTaskEntity();
            patch.setId(row.getId());
            patch.setStatus(status.isBlank() ? row.getStatus() : status);
            patch.setExitCode(exitCode);
            // 输出尾部：前端面板据此显示"当前跑到哪一行"，不必再点开看输出
            String tail = text(view.get("tail"));
            patch.setPreview(tail.isBlank() ? row.getPreview() : trim(tail, 2000));
            patch.setHeartbeatAt(LocalDateTime.now(ZoneOffset.UTC));
            patch.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            if (!"RUNNING".equals(patch.getStatus())) {
                patch.setEndedAt(LocalDateTime.now(ZoneOffset.UTC));
            }
            mapper.updateById(patch);
        }
        markStale();
    }

    /** 库里 RUNNING 但心跳过期的行：agent 已经不再持有它们。 */
    private void markStale() {
        LocalDateTime threshold = LocalDateTime.now(ZoneOffset.UTC)
                .minusSeconds(Math.max(30, props.getBg().getStaleSec()));
        try {
            mapper.update(null, Wrappers.<BgTaskEntity>lambdaUpdate()
                    .eq(BgTaskEntity::getStatus, "RUNNING")
                    .lt(BgTaskEntity::getHeartbeatAt, threshold)
                    .set(BgTaskEntity::getStatus, "INTERRUPTED")
                    .set(BgTaskEntity::getEndedAt, LocalDateTime.now(ZoneOffset.UTC))
                    .set(BgTaskEntity::getUpdatedAt, LocalDateTime.now(ZoneOffset.UTC)));
        } catch (Exception ex) {
            log.debug("标记过期后台任务失败：{}", ex.toString());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        // 启动时先不动：agent 可能还活着（只重启了后端）。
        // 由第一次列表查询或心跳超时把它们标成 INTERRUPTED，避免误杀正在跑的任务。
        long running = 0;
        try {
            running = mapper.selectCount(Wrappers.<BgTaskEntity>lambdaQuery()
                    .eq(BgTaskEntity::getStatus, "RUNNING"));
        } catch (Exception ex) {
            log.debug("统计后台任务失败：{}", ex.toString());
        }
        if (running > 0) {
            log.info("启动恢复：{} 个后台任务仍标记为 RUNNING，等待心跳判定", running);
        }
    }

    private void markInterrupted(BgTaskEntity row, String reason) {
        BgTaskEntity patch = new BgTaskEntity();
        patch.setId(row.getId());
        patch.setStatus("INTERRUPTED");
        patch.setEndedAt(LocalDateTime.now(ZoneOffset.UTC));
        patch.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(patch);
        log.warn("后台任务标为 INTERRUPTED：id={} 原因={}", row.getId(), reason);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String trim(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max);
    }
}
