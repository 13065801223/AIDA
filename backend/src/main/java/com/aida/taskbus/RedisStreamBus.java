package com.aida.taskbus;

import com.aida.common.Ulid;
import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Redis Stream 实现（dev / desktop）。
 *
 * <p>Stream 在这里的角色是**唤醒信号**，不是消息真相：</p>
 * <ol>
 *   <li>publish 先落库，再往 stream 里塞一条 {id}；</li>
 *   <li>worker 每次 poll 先读 stream（顺手 ACK 掉消费组里的条目），再去数据库
 *       按 next_attempt_at 领取；</li>
 *   <li>读不到、Redis 挂了、Stream 被清空——都不影响正确性，最坏退化成"一个轮询周期
 *       的延迟"，而轮询周期是秒级的。</li>
 * </ol>
 *
 * <p>为什么不把消息体放 Stream：重试/死信/去重/重启恢复都要访问数据库，
 * 两份状态一定会不一致。Stream 只做"踢一脚"，状态只有一份。</p>
 */
public class RedisStreamBus extends AbstractDbTaskBus {

    private static final Logger log = LoggerFactory.getLogger(RedisStreamBus.class);

    private static final String GROUP = "aida-workers";
    private static final long TRIM_MAX = 5_000L;

    private final StringRedisTemplate redis;
    private final String consumer = "worker-" + Ulid.next();

    public RedisStreamBus(TaskMessageStore store, AidaProperties props,
                          ObjectMapper objectMapper, StringRedisTemplate redis) {
        super(store, props, objectMapper);
        this.redis = redis;
    }

    private String keyOf(String topic) {
        String prefix = props.getTaskbus().getKeyPrefix();
        String base = (prefix == null || prefix.isBlank()) ? "aida:bus" : prefix;
        return base + ":" + topic;
    }

    @Override
    protected void signal(String topic, String messageId) {
        String key = keyOf(topic);
        redis.opsForStream().add(MapRecord.create(key, Map.of("id", messageId)));
        try {
            redis.opsForStream().trim(key, TRIM_MAX);
        } catch (Exception ignored) {
            // XTRIM 失败只影响内存占用，不影响语义
        }
    }

    @Override
    public List<TaskMessage> poll(String topic, int max) {
        wake(topic);
        return super.poll(topic, max);
    }

    /** 读一次 stream 并把读到条目 ACK 掉——它们只承担"有新任务"的信号作用。 */
    private void wake(String topic) {
        String key = keyOf(topic);
        try {
            ensureGroup(key);
            // 泛型由 StreamOffset 推成 <String,Object,Object>，这里只用 RecordId，不做类型断言
            var records = redis.opsForStream().read(
                    Consumer.from(GROUP, consumer),
                    StreamReadOptions.empty().count(50).block(Duration.ofMillis(300)),
                    StreamOffset.create(key, ReadOffset.lastConsumed()));
            if (records == null || records.isEmpty()) {
                return;
            }
            for (var record : records) {
                redis.opsForStream().acknowledge(key, GROUP, record.getId());
            }
        } catch (Exception ex) {
            // 首次投递前 key 不存在、Redis 抖动、消费组被删——都退化为纯轮询
            log.debug("读取 Stream 唤醒信号失败（退化为数据库轮询）：topic={} err={}", topic, ex.toString());
        }
    }

    private void ensureGroup(String key) {
        try {
            redis.opsForStream().createGroup(key, ReadOffset.from("0"), GROUP);
        } catch (Exception ex) {
            String text = String.valueOf(ex.getMessage());
            if (!text.contains("BUSYGROUP") && !text.contains("already exists")) {
                throw ex;
            }
        }
    }
}
