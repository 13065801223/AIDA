package com.aida.taskbus;

import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TaskBus 的重试/死信策略与 worker 的 ack 行为。
 *
 * <p>这两条是最容易被"看起来能跑"掩盖的地方：重试次数差一次、或者失败后忘了
 * ack 导致同一条消息被无限重投。用假总线 + mock store 把策略钉死，
 * 不依赖 Redis 与数据库。</p>
 */
class TaskBusTest {

    private AidaProperties props(int maxAttempts) {
        AidaProperties props = new AidaProperties();
        props.getTaskbus().setMaxAttempts(maxAttempts);
        props.getTaskbus().setBackoffSec(1);
        return props;
    }

    @Test
    @DisplayName("未到上限：重试并排下一次时间，不进死信")
    void retryBeforeLimit() {
        TaskMessageStore store = mock(TaskMessageStore.class);
        InProcessTaskBus bus = new InProcessTaskBus(store, props(3), new ObjectMapper());
        TaskMessage message = new TaskMessage("m1", TaskTopics.RUN_START, "{}", 1);

        boolean dead = bus.retry(message, "boom");

        assertThat(dead).isFalse();
        verify(store).retry(eq("m1"), eq("boom"), any());
        verify(store, never()).dead(anyString(), anyString());
    }

    @Test
    @DisplayName("到达上限：直接进死信，不再排重试")
    void deadAtLimit() {
        TaskMessageStore store = mock(TaskMessageStore.class);
        InProcessTaskBus bus = new InProcessTaskBus(store, props(3), new ObjectMapper());
        TaskMessage message = new TaskMessage("m2", TaskTopics.RUN_START, "{}", 3);

        boolean dead = bus.retry(message, "still broken");

        assertThat(dead).isTrue();
        verify(store).dead("m2", "still broken");
        verify(store, never()).retry(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("投递会把 JSON 落库并返回消息 id")
    void publishPersists() {
        TaskMessageStore store = mock(TaskMessageStore.class);
        when(store.enqueue(eq(TaskTopics.RUN_START), any(), anyString())).thenReturn("msg-1");
        InProcessTaskBus bus = new InProcessTaskBus(store, props(3), new ObjectMapper());

        String id = bus.publish(TaskTopics.RUN_START, "task:slot", Map.of("taskId", "t1"));

        assertThat(id).isEqualTo("msg-1");
        verify(store).enqueue(eq(TaskTopics.RUN_START), eq("task:slot"), anyString());
    }

    @Test
    @DisplayName("worker：成功 ack，失败走 retry，一条失败不影响同批其它条")
    void workerAckAndRetry() {
        TaskMessageStore store = mock(TaskMessageStore.class);
        // 记录型假总线：只关心 worker 调了哪个方法
        RecordingBus bus = new RecordingBus();
        List<TaskMessage> batch = List.of(
                new TaskMessage("ok-1", TaskTopics.RUN_START, "{}", 1),
                new TaskMessage("bad-1", TaskTopics.RUN_START, "{}", 1));
        bus.batch = batch;

        TaskHandler handler = message -> {
            if (message.id().startsWith("bad")) {
                throw new IllegalStateException("模型未配置");
            }
        };
        TaskSubscriber subscriber = new TaskSubscriber() {
            @Override
            public String topic() {
                return TaskTopics.RUN_START;
            }

            @Override
            public TaskHandler handler() {
                return handler;
            }
        };
        TaskBusWorker worker = new TaskBusWorker(bus, store, props(3), List.of(subscriber));

        worker.dispatch();

        // dispatch 现在是"按主题丢到单线程执行"，不再同步阻塞调度线程：
        // 长任务（500MB 解析）不能把别的主题一起堵死。断言前要等它跑完。
        awaitUntil(() -> bus.acked.size() == 1 && bus.retried.size() == 1);

        assertThat(bus.acked).containsExactly("ok-1");
        assertThat(bus.retried).hasSize(1);
        assertThat(bus.retried.get(0)).contains("bad-1");
    }

    @Test
    @DisplayName("长任务心跳会续租到 store（否则会被当成孤儿重领）")
    void heartbeatForwardsToStore() {
        TaskMessageStore store = mock(TaskMessageStore.class);
        InProcessTaskBus bus = new InProcessTaskBus(store, props(3), new ObjectMapper());

        bus.heartbeat(new TaskMessage("m9", TaskTopics.KB_INGEST, "{}", 1));

        verify(store).heartbeat("m9");
    }

    private static void awaitUntil(java.util.function.BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 最小假总线：只实现 worker 用到的 ack/retry/deadLetter。 */
    private static final class RecordingBus implements TaskBus {

        private List<TaskMessage> batch = List.of();
        private final List<String> acked = new ArrayList<>();
        private final List<String> retried = new ArrayList<>();

        @Override
        public String publish(String topic, String dedupKey, Map<String, Object> payload) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void subscribe(String topic, TaskHandler handler) {
            // worker 构造时会订阅，这里不需要保存
        }

        @Override
        public void ack(TaskMessage message) {
            acked.add(message.id());
        }

        @Override
        public boolean retry(TaskMessage message, String error) {
            retried.add(message.id() + ":" + error);
            return false;
        }

        @Override
        public void deadLetter(TaskMessage message, String error) {
            retried.add(message.id() + ":DEAD:" + error);
        }

        @Override
        public List<TaskMessage> poll(String topic, int max) {
            List<TaskMessage> current = batch;
            batch = List.of();
            return current;
        }
    }
}
