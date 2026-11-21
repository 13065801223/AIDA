package com.aida.common.event;

import java.util.List;
import java.util.Map;

/**
 * 一次 run 的检索引用（M3）。
 *
 * <p>用事件解耦：{@code run} 负责"把 agent 的引用事件搬出来"，
 * {@code knowledge} 负责"落库与查询"，两者不互相引用内部实现（ADR-0001 §4）。</p>
 *
 * @param items 每项含 docId / docName / chunkId / seq / score / quote
 */
public record CitationsEvent(String runId, String sessionId, String userId, List<Map<String, Object>> items) {

    public CitationsEvent {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
