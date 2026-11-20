package com.aida.taskbus;

import com.aida.config.AidaProperties;
import com.aida.taskbus.store.TaskMessageStore;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 进程内实现（desktop / 单测）。
 *
 * <p>没有第二个进程，就不需要中间件：投递只落库，由 worker 的轮询领取。
 * 保留这个实现的意义有两个：</p>
 * <ul>
 *   <li>桌面版（SQLite + 单进程）不该为了"后台任务"再装一个 Redis；</li>
 *   <li>它证明 {@code TaskBus} 抽象不是"Redis 的形状"——换实现不需要动业务代码。</li>
 * </ul>
 */
public class InProcessTaskBus extends AbstractDbTaskBus {

    public InProcessTaskBus(TaskMessageStore store, AidaProperties props, ObjectMapper objectMapper) {
        super(store, props, objectMapper);
    }
}
