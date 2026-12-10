package com.aida.run.service;

/**
 * 取消信号（M2 §6）的出口。
 *
 * <p>取消有两条路：内部 HTTP 让 agent 进程里的 task 立刻停；共享存储上的标记
 * 让"另一个进程/另一台机器"也能看到。dev/server 用 Redis，desktop 没有 Redis，
 * 但那条链路上后端与 agent 同机、且 HTTP 那条路本身就够用，所以用进程内实现。</p>
 *
 * <p>抽出接口是为了让 {@code RunService} 不感知部署形态：它只负责"标记一下"。</p>
 */
public interface CancelSignal {

    /** 标记某个 run 需要取消；实现必须自行吞掉失败（取消流程不能被存储故障阻塞）。 */
    void mark(String runId);
}
