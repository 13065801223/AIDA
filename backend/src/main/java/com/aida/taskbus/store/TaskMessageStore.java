package com.aida.taskbus.store;

import com.aida.common.Ulid;
import com.aida.taskbus.TaskMessage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * 队列的持久化门面：**所有** TaskBus 实现共用它。
 *
 * <p>为什么把持久化收到这里：任务不能只存在于中间件里。Redis Stream 会丢
 * （没开 AOF、被 flush、换了实例），换 RabbitMQ 时又要重写一套落库逻辑。
 * 现在的口径是"数据库是唯一真相，中间件只负责把等待时间从秒级压到毫秒级"。</p>
 *
 * <p>领取用"条件 UPDATE 抢占"而不是 SELECT ... FOR UPDATE：MySQL/SQLite 都支持，
 * 不依赖事务隔离级别，多实例部署时也只有一个消费者能抢到同一行。</p>
 */
@Repository
public class TaskMessageStore {

    private static final Logger log = LoggerFactory.getLogger(TaskMessageStore.class);

    public static final String PENDING = "PENDING";
    public static final String PROCESSING = "PROCESSING";
    public static final String DONE = "DONE";
    public static final String DEAD = "DEAD";

    private final TaskMessageMapper mapper;

    public TaskMessageStore(TaskMessageMapper mapper) {
        this.mapper = mapper;
    }

    /** 投递：同 topic + dedupKey 且未终结时直接复用，保证"同一件事只做一次"。 */
    public String enqueue(String topic, String dedupKey, String payload) {
        if (dedupKey != null && !dedupKey.isBlank()) {
            TaskMessageEntity existing = findActive(topic, dedupKey);
            if (existing != null) {
                log.debug("任务已存在，跳过重复投递：topic={} dedup={} id={}", topic, dedupKey, existing.getId());
                return existing.getId();
            }
        }
        LocalDateTime now = now();
        TaskMessageEntity entity = new TaskMessageEntity();
        entity.setId(Ulid.next());
        entity.setTopic(topic);
        entity.setDedupKey(dedupKey);
        entity.setPayload(payload == null ? "{}" : payload);
        entity.setStatus(PENDING);
        entity.setAttempts(0);
        entity.setNextAttemptAt(now);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        mapper.insert(entity);
        return entity.getId();
    }

    /**
     * 领取一批到期任务。
     *
     * <p>先回收孤儿（进程崩溃时停在 PROCESSING 的行），再按
     * {@code next_attempt_at} 升序领取，保证重试的消息不会永远排在队尾。</p>
     */
    public List<TaskMessage> claim(String topic, int max, int leaseSec) {
        reclaimOrphans(leaseSec);
        LocalDateTime now = now();
        List<TaskMessageEntity> due = mapper.selectList(Wrappers.<TaskMessageEntity>lambdaQuery()
                .eq(TaskMessageEntity::getTopic, topic)
                .eq(TaskMessageEntity::getStatus, PENDING)
                .le(TaskMessageEntity::getNextAttemptAt, now)
                .orderByAsc(TaskMessageEntity::getNextAttemptAt)
                .last("LIMIT " + Math.max(1, max)));

        List<TaskMessage> claimed = new ArrayList<>(due.size());
        for (TaskMessageEntity row : due) {
            int affected = mapper.update(null, Wrappers.<TaskMessageEntity>lambdaUpdate()
                    .eq(TaskMessageEntity::getId, row.getId())
                    .eq(TaskMessageEntity::getStatus, PENDING)
                    .set(TaskMessageEntity::getStatus, PROCESSING)
                    .set(TaskMessageEntity::getAttempts, (row.getAttempts() == null ? 0 : row.getAttempts()) + 1)
                    .set(TaskMessageEntity::getUpdatedAt, now));
            if (affected == 0) {
                continue; // 被别的消费者抢走了
            }
            int attempts = (row.getAttempts() == null ? 0 : row.getAttempts()) + 1;
            claimed.add(new TaskMessage(row.getId(), row.getTopic(), row.getPayload(), attempts));
        }
        return claimed;
    }

    public void ack(String id) {
        touch(id, DONE, null, null);
    }

    /**
     * 续租：只推进 updated_at（租约以它为准），不改状态、不改 attempts。
     *
     * <p>只对 PROCESSING 生效：任务已经 ack/重排之后再心跳一次，不能把它从终态拽回来。</p>
     */
    public void heartbeat(String id) {
        try {
            mapper.update(null, Wrappers.<TaskMessageEntity>lambdaUpdate()
                    .eq(TaskMessageEntity::getId, id)
                    .eq(TaskMessageEntity::getStatus, PROCESSING)
                    .set(TaskMessageEntity::getUpdatedAt, now()));
        } catch (Exception ex) {
            log.warn("任务续租失败（继续执行）：id={} err={}", id, ex.toString());
        }
    }

    public void retry(String id, String error, LocalDateTime nextAttemptAt) {
        touch(id, PENDING, error, nextAttemptAt);
    }

    public void dead(String id, String error) {
        touch(id, DEAD, error, null);
    }

    private void touch(String id, String status, String error, LocalDateTime nextAttemptAt) {
        String trimmed = error == null ? null : (error.length() > 1000 ? error.substring(0, 1000) : error);
        var update = Wrappers.<TaskMessageEntity>lambdaUpdate()
                .eq(TaskMessageEntity::getId, id)
                .set(TaskMessageEntity::getStatus, status)
                .set(TaskMessageEntity::getUpdatedAt, now());
        if (trimmed != null) {
            update.set(TaskMessageEntity::getLastError, trimmed);
        }
        if (nextAttemptAt != null) {
            update.set(TaskMessageEntity::getNextAttemptAt, nextAttemptAt);
        }
        mapper.update(null, update);
    }

    /** 把超租约的 PROCESSING 放回队列：只会发生在进程崩溃/被 kill 时。 */
    public int reclaimOrphans(int leaseSec) {
        LocalDateTime threshold = now().minusSeconds(Math.max(10, leaseSec));
        try {
            return mapper.update(null, Wrappers.<TaskMessageEntity>lambdaUpdate()
                    .eq(TaskMessageEntity::getStatus, PROCESSING)
                    .lt(TaskMessageEntity::getUpdatedAt, threshold)
                    .set(TaskMessageEntity::getStatus, PENDING)
                    .set(TaskMessageEntity::getUpdatedAt, now()));
        } catch (Exception ex) {
            log.warn("回收孤儿任务失败：{}", ex.toString());
            return 0;
        }
    }

    /** 启动恢复：进程重启后把还没终结的任务重新排队（等同一次强制回收）。 */
    public int requeueUnfinished() {
        try {
            return mapper.update(null, Wrappers.<TaskMessageEntity>lambdaUpdate()
                    .eq(TaskMessageEntity::getStatus, PROCESSING)
                    .set(TaskMessageEntity::getStatus, PENDING)
                    .set(TaskMessageEntity::getUpdatedAt, now()));
        } catch (Exception ex) {
            log.warn("重启重排任务失败：{}", ex.toString());
            return 0;
        }
    }

    public long countByStatus(String status) {
        try {
            return mapper.selectCount(Wrappers.<TaskMessageEntity>lambdaQuery()
                    .eq(TaskMessageEntity::getStatus, status));
        } catch (Exception ex) {
            return 0;
        }
    }

    private TaskMessageEntity findActive(String topic, String dedupKey) {
        try {
            return mapper.selectOne(Wrappers.<TaskMessageEntity>lambdaQuery()
                    .eq(TaskMessageEntity::getTopic, topic)
                    .eq(TaskMessageEntity::getDedupKey, dedupKey)
                    .in(TaskMessageEntity::getStatus, List.of(PENDING, PROCESSING))
                    .orderByDesc(TaskMessageEntity::getCreatedAt)
                    .last("LIMIT 1"));
        } catch (Exception ex) {
            log.warn("按 dedupKey 查任务失败（按不存在处理）：{}", ex.toString());
            return null;
        }
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
