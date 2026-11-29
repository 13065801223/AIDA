package com.aida.schedule.service;

import com.aida.chat.service.ConversationService;
import com.aida.chat.store.ChatSessionEntity;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.OwnershipGuard;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.config.AidaProperties;
import com.aida.run.service.RunService;
import com.aida.schedule.domain.CronExpression;
import com.aida.schedule.store.ScheduledTaskEntity;
import com.aida.schedule.store.ScheduledTaskMapper;
import com.aida.taskbus.TaskBus;
import com.aida.taskbus.TaskTopics;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 定时任务：CRUD + 到点派发。
 *
 * <p>两条关键路径是分开的：</p>
 * <ol>
 *   <li><b>扫描</b>（{@code ScheduledTaskJob}）：只做"到期 → 投递 → 推进 next_run_at"，
 *       不直接跑 run——跑 run 可能耗时很久，扫描线程不能被它拖住；</li>
 *   <li><b>派发</b>（{@code ScheduleRunHandler}）：从 TaskBus 领到消息后才真正
 *       调 {@code RunService.start}，失败由 TaskBus 重试（最多 3 次后进死信）。</li>
 * </ol>
 *
 * <p>同一次计划点用 {@code taskId:slot} 做 dedupKey：扫描重复、进程重启、
 * 重试都不会让同一个时间点跑两遍。</p>
 */
@Service
public class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);

    private final ScheduledTaskMapper mapper;
    private final ConversationService conversations;
    private final SoftDeleteService softDelete;
    private final TaskBus taskBus;
    private final RunService runService;
    private final ObjectMapper objectMapper;
    private final AidaProperties props;

    public ScheduleService(ScheduledTaskMapper mapper, ConversationService conversations,
                           SoftDeleteService softDelete, TaskBus taskBus, RunService runService,
                           ObjectMapper objectMapper, AidaProperties props) {
        this.mapper = mapper;
        this.conversations = conversations;
        this.softDelete = softDelete;
        this.taskBus = taskBus;
        this.runService = runService;
        this.objectMapper = objectMapper;
        this.props = props;
    }

    // ------------------------------------------------------------------ 查询

    public List<ScheduledTaskEntity> list(String userId, int limit) {
        return mapper.selectList(Wrappers.<ScheduledTaskEntity>lambdaQuery()
                .eq(ScheduledTaskEntity::getUserId, userId)
                .orderByDesc(ScheduledTaskEntity::getCreatedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 200))));
    }

    public ScheduledTaskEntity require(String id, String userId) {
        ScheduledTaskEntity entity = mapper.selectById(id);
        if (entity == null) {
            throw new BizException(ErrorCode.SCHEDULE_NOT_FOUND);
        }
        OwnershipGuard.check(userId, entity.getUserId(), "定时任务");
        return entity;
    }

    /** 未来几次触发时间（给前端做"看起来对不对"的校验，最多算 3 次）。 */
    public List<String> preview(String cron, int count) {
        CronExpression expression = parse(cron);
        LocalDateTime cursor = LocalDateTime.now(ZoneOffset.UTC);
        java.util.ArrayList<String> result = new java.util.ArrayList<>();
        for (int i = 0; i < Math.max(1, Math.min(count, 5)); i++) {
            cursor = expression.next(cursor);
            result.add(cursor.toString());
        }
        return result;
    }

    // ------------------------------------------------------------------ 写入

    public ScheduledTaskEntity create(String userId, String name, String cron, String prompt, Boolean enabled) {
        CronExpression expression = parse(cron);
        LocalDateTime now = now();
        ScheduledTaskEntity entity = new ScheduledTaskEntity();
        entity.setId(Ulid.next());
        entity.setUserId(userId);
        entity.setName(trim(name, 120, "未命名任务"));
        entity.setCron(cron.trim());
        entity.setPrompt(prompt == null ? "" : prompt.trim());
        entity.setEntry(props.getSchedule().getEntry());
        entity.setEnabled(enabled == null || enabled);
        entity.setNextRunAt(entity.getEnabled() ? expression.next(now) : null);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        mapper.insert(entity);
        log.info("定时任务已创建：id={} cron={} next={}", entity.getId(), entity.getCron(), entity.getNextRunAt());
        return entity;
    }

    public ScheduledTaskEntity update(String id, String userId, String name, String cron,
                                      String prompt, Boolean enabled) {
        ScheduledTaskEntity entity = require(id, userId);
        LocalDateTime now = now();
        if (name != null && !name.isBlank()) {
            entity.setName(trim(name, 120, entity.getName()));
        }
        if (cron != null && !cron.isBlank()) {
            CronExpression expression = parse(cron);
            entity.setCron(cron.trim());
            entity.setNextRunAt(expression.next(now));
        }
        if (prompt != null) {
            entity.setPrompt(prompt.trim());
        }
        if (enabled != null) {
            entity.setEnabled(enabled);
            if (enabled) {
                entity.setNextRunAt(parse(entity.getCron()).next(now));
            } else {
                entity.setNextRunAt(null);
            }
        }
        entity.setUpdatedAt(now);
        mapper.updateById(entity);
        // updateById 默认跳过 null 字段，"停用后把 next_run_at 清空"必须显式 set
        if (entity.getNextRunAt() == null) {
            setNextRunAt(id, null);
        }
        return entity;
    }

    @Transactional
    public void delete(String id, String userId, String operator) {
        require(id, userId);
        softDelete.markDeleted(SoftDeleteTable.SCHEDULED_TASK, id, operator);
    }

    public ScheduledTaskEntity toggle(String id, String userId, boolean enabled) {
        return update(id, userId, null, null, null, enabled);
    }

    /**
     * 距下一次到期还有多少毫秒；没有启用的任务返回 -1。
     *
     * <p>给扫描器做"精确唤醒"用：15 秒轮询只是兜底，真正到点靠一次一次性定时，
     * 否则用户写 `0 9 * * *` 实际会在 9:00:00–9:00:15 之间某个时刻才跑。</p>
     */
    public long millisToNextDue() {
        try {
            ScheduledTaskEntity next = mapper.selectOne(Wrappers.<ScheduledTaskEntity>lambdaQuery()
                    .eq(ScheduledTaskEntity::getEnabled, true)
                    .isNotNull(ScheduledTaskEntity::getNextRunAt)
                    .orderByAsc(ScheduledTaskEntity::getNextRunAt)
                    .last("LIMIT 1"));
            if (next == null || next.getNextRunAt() == null) {
                return -1;
            }
            long millis = java.time.Duration.between(now(), next.getNextRunAt()).toMillis();
            return Math.max(0, millis);
        } catch (Exception ex) {
            log.warn("计算下一次定时任务时间失败：{}", ex.toString());
            return -1;
        }
    }

    // ------------------------------------------------------------------ 派发

    /** 手动"立即执行"：投一条任务，不推进 next_run_at（不干扰原有节奏）。 */
    public String runNow(String id, String userId) {
        ScheduledTaskEntity entity = require(id, userId);
        Map<String, Object> payload = Map.of("taskId", entity.getId(), "trigger", "MANUAL");
        return taskBus.publish(TaskTopics.RUN_START, null, payload);
    }

    /**
     * 到点扫描：把每一条到期任务投进 TaskBus，并立刻推进 next_run_at。
     *
     * <p>先投递再推进：如果投递抛异常，next_run_at 保持原值，下一轮扫描会重来；
     * 如果投递成功但进程在推进前崩了，dedupKey（taskId:slot）会挡住重复执行。</p>
     */
    public int scanDue() {
        LocalDateTime now = now();
        List<ScheduledTaskEntity> due = mapper.selectList(Wrappers.<ScheduledTaskEntity>lambdaQuery()
                .eq(ScheduledTaskEntity::getEnabled, true)
                .isNotNull(ScheduledTaskEntity::getNextRunAt)
                .le(ScheduledTaskEntity::getNextRunAt, now)
                .orderByAsc(ScheduledTaskEntity::getNextRunAt)
                .last("LIMIT " + Math.max(1, props.getSchedule().getBatchSize())));
        int fired = 0;
        for (ScheduledTaskEntity task : due) {
            String slot = task.getNextRunAt() == null ? "unknown" : task.getNextRunAt().toString();
            String dedupKey = task.getId() + ":" + slot;
            try {
                taskBus.publish(TaskTopics.RUN_START, dedupKey,
                        Map.of("taskId", task.getId(), "trigger", "CRON", "slot", slot));
                advance(task, now);
                fired++;
            } catch (Exception ex) {
                log.warn("定时任务投递失败（保持原 next_run_at，下一轮重试）：id={} err={}",
                        task.getId(), ex.toString());
            }
        }
        return fired;
    }

    private void advance(ScheduledTaskEntity task, LocalDateTime now) {
        LocalDateTime next;
        try {
            next = parse(task.getCron()).next(now);
        } catch (RuntimeException ex) {
            log.error("定时任务 cron 失效，已自动停用：id={} cron={} err={}",
                    task.getId(), task.getCron(), ex.toString());
            next = null;
        }
        ScheduledTaskEntity patch = new ScheduledTaskEntity();
        patch.setId(task.getId());
        patch.setLastRunAt(now);
        if (next == null) {
            patch.setEnabled(false);
        }
        patch.setUpdatedAt(now);
        mapper.updateById(patch);
        setNextRunAt(task.getId(), next);
    }

    private void setNextRunAt(String id, LocalDateTime next) {
        mapper.update(null, Wrappers.<ScheduledTaskEntity>lambdaUpdate()
                .eq(ScheduledTaskEntity::getId, id)
                .set(ScheduledTaskEntity::getNextRunAt, next)
                .set(ScheduledTaskEntity::getUpdatedAt, now()));
    }

    /**
     * 从 TaskBus 领到消息后真正执行：确保有会话，然后交给 {@link RunService}。
     *
     * <p>会话复用而不是每次新建：定时任务的价值在于"每天在同一个地方看结果"，
     * 每跑一次建一个会话会让列表很快被冲垮。</p>
     */
    public String dispatch(String taskId, String trigger) {
        ScheduledTaskEntity task = mapper.selectById(taskId);
        if (task == null) {
            throw new BizException(ErrorCode.SCHEDULE_NOT_FOUND);
        }
        if (!Boolean.TRUE.equals(task.getEnabled()) && !"MANUAL".equalsIgnoreCase(trigger)) {
            log.info("定时任务已停用，跳过执行：id={}", taskId);
            return null;
        }
        String sessionId = task.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            ChatSessionEntity session = conversations.createSession(
                    task.getUserId(), "定时：" + task.getName(), props.getSchedule().getEntry());
            sessionId = session.getId();
            ScheduledTaskEntity patch = new ScheduledTaskEntity();
            patch.setId(taskId);
            patch.setSessionId(sessionId);
            patch.setUpdatedAt(now());
            mapper.updateById(patch);
        }
        String traceId = "sched-" + Ulid.next();
        // 定时任务的输入是纯文本 prompt：附件只能由人发起（远程入口同理）
        RunService.StartResult result = runService.start(sessionId, task.getPrompt(),
                java.util.List.of(), java.util.List.of(), task.getUserId(), traceId);
        ScheduledTaskEntity patch = new ScheduledTaskEntity();
        patch.setId(taskId);
        patch.setLastRunId(result.runId());
        patch.setLastStatus("RUNNING");
        patch.setUpdatedAt(now());
        mapper.updateById(patch);
        log.info("定时任务已触发：id={} run={} session={} trigger={}",
                taskId, result.runId(), sessionId, trigger);
        return result.runId();
    }

    // ------------------------------------------------------------------ 结果回写

    /** run 结束时回写 last_status（订阅 {@code RunFinishedEvent}）。 */
    @org.springframework.context.event.EventListener
    public void onRunFinished(com.aida.common.event.RunFinishedEvent event) {
        try {
            ScheduledTaskEntity patch = new ScheduledTaskEntity();
            patch.setLastStatus(event.status());
            patch.setUpdatedAt(now());
            mapper.update(patch, Wrappers.<ScheduledTaskEntity>lambdaUpdate()
                    .eq(ScheduledTaskEntity::getLastRunId, event.runId()));
        } catch (Exception ex) {
            log.warn("回写定时任务结果失败：run={} status={} err={}",
                    event.runId(), event.status(), ex.toString());
        }
    }

    // ------------------------------------------------------------------ 辅助

    private CronExpression parse(String cron) {
        try {
            return CronExpression.parse(cron);
        } catch (IllegalArgumentException ex) {
            throw new BizException(ErrorCode.SCHEDULE_CRON_INVALID, ex.getMessage());
        }
    }

    private static String trim(String text, int max, String fallback) {
        if (text == null || text.isBlank()) {
            return fallback == null ? "" : fallback;
        }
        String compact = text.strip();
        return compact.length() <= max ? compact : compact.substring(0, max);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    /** 供接口回显"下一次触发"文本，避免每个调用点自己格式化。 */
    public Map<String, Object> view(ScheduledTaskEntity entity) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", entity.getId());
        map.put("name", entity.getName());
        map.put("cron", entity.getCron());
        map.put("prompt", entity.getPrompt());
        map.put("entry", entity.getEntry());
        map.put("enabled", Boolean.TRUE.equals(entity.getEnabled()));
        map.put("sessionId", entity.getSessionId());
        map.put("nextRunAt", entity.getNextRunAt());
        map.put("lastRunAt", entity.getLastRunAt());
        map.put("lastRunId", entity.getLastRunId());
        map.put("lastStatus", entity.getLastStatus());
        map.put("createdAt", entity.getCreatedAt());
        return map;
    }
}
