package com.aida.run.service;

import com.aida.common.Ulid;
import com.aida.run.RunEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.aida.run.entity.RunEventEntity;
import com.aida.run.mapper.RunEventMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * run 事件落库：**200ms 合并帧写入**（任务卡 §6）。
 *
 * <p>为什么不在每个事件到达时直接 insert：一次带工具的对话会产生上百条
 * {@code message.delta}，逐条写会把数据库打成一秒几千次小事务，而 SSE 本身
 * 已经实时推给前端了——落库只为"断线续传"，晚 200ms 完全可以接受。</p>
 *
 * <p>刻意**不做 delta 合并**（把同一 messageId 的多个 delta 拼成一条）：
 * seq 是补发游标，一旦两行合成一行，正在收流的客户端重连时按
 * {@code seq > lastEventId} 会漏掉后半段文本。批量 insert 已经够省。</p>
 */
@Component
public class RunEventWriter {

    private static final Logger log = LoggerFactory.getLogger(RunEventWriter.class);

    private final RunEventMapper runEventMapper;
    private final ObjectMapper objectMapper;
    private final Map<String, ConcurrentLinkedQueue<RunEvent>> buffers = new ConcurrentHashMap<>();

    public RunEventWriter(RunEventMapper runEventMapper, ObjectMapper objectMapper) {
        this.runEventMapper = runEventMapper;
        this.objectMapper = objectMapper;
    }

    public void append(String runId, RunEvent event) {
        buffers.computeIfAbsent(runId, key -> new ConcurrentLinkedQueue<>()).add(event);
    }

    /** 立即刷某个 run 的缓冲（跑完/失败时调用，保证前端重连能立刻补到）。 */
    public void flushRun(String runId) {
        ConcurrentLinkedQueue<RunEvent> queue = buffers.get(runId);
        if (queue == null) {
            return;
        }
        List<RunEvent> batch = drain(queue);
        if (!batch.isEmpty()) {
            persist(runId, batch);
        }
        if (queue.isEmpty()) {
            buffers.remove(runId, queue);
        }
    }

    @Scheduled(fixedDelayString = "${aida.run.event-flush-ms:200}")
    public void flushAll() {
        for (Map.Entry<String, ConcurrentLinkedQueue<RunEvent>> entry : buffers.entrySet()) {
            List<RunEvent> batch = drain(entry.getValue());
            if (!batch.isEmpty()) {
                persist(entry.getKey(), batch);
            }
        }
        buffers.entrySet().removeIf(e -> e.getValue().isEmpty());
    }

    private List<RunEvent> drain(ConcurrentLinkedQueue<RunEvent> queue) {
        List<RunEvent> batch = new ArrayList<>();
        RunEvent event;
        while ((event = queue.poll()) != null) {
            batch.add(event);
        }
        return batch;
    }

    private void persist(String runId, List<RunEvent> batch) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        try {
            for (RunEvent event : batch) {
                RunEventEntity entity = new RunEventEntity();
                entity.setId(Ulid.next());
                entity.setRunId(runId);
                entity.setSeq(event.seq());
                entity.setType(event.type());
                entity.setPayload(objectMapper.writeValueAsString(event.data()));
                entity.setCreatedAt(now);
                runEventMapper.insert(entity);
            }
        } catch (Exception ex) {
            // 落库失败不能拖垮实时流：内存通道仍然可用，前端只是失去补发能力
            log.warn("run_event 批量写入失败：runId={} 条数={} err={}", runId, batch.size(), ex.toString());
        }
    }

    /** 已落库的最大 seq（前端刷新后用它当补发起点）。 */
    public long maxSeq(String runId) {
        try {
            return runEventMapper.maxSeq(runId);
        } catch (Exception ex) {
            log.warn("查询 run 事件最大 seq 失败：runId={} err={}", runId, ex.toString());
            return 0L;
        }
    }

    /** 补发用：按 seq 升序取 lastEventId 之后的事件。只用 LIMIT，兼容双方言。 */
    public List<RunEvent> loadAfter(String runId, long afterSeq, int limit) {
        List<RunEventEntity> rows = runEventMapper.selectList(Wrappers.<RunEventEntity>lambdaQuery()
                .eq(RunEventEntity::getRunId, runId)
                .gt(RunEventEntity::getSeq, afterSeq)
                .orderByAsc(RunEventEntity::getSeq)
                .last("LIMIT " + Math.max(1, Math.min(limit, 2000))));
        List<RunEvent> events = new ArrayList<>(rows.size());
        for (RunEventEntity row : rows) {
            Map<String, Object> data;
            try {
                data = objectMapper.readValue(row.getPayload(),
                        new com.fasterxml.jackson.core.type.TypeReference<>() {
                        });
            } catch (Exception ex) {
                data = Map.of("raw", row.getPayload() == null ? "" : row.getPayload());
            }
            events.add(new RunEvent(row.getSeq() == null ? 0L : row.getSeq(), row.getType(), data));
        }
        return events;
    }
}
