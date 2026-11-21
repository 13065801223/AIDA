package com.aida.knowledge.service;

import com.aida.common.event.CitationsEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 把 run 侧发来的引用事件落库（M3）。
 *
 * <p>为什么引用要落库而不是只在前端内存里：刷新页面、换设备、翻历史会话时，
 * "这句话是从哪份文档的哪一段来的"必须还在。这是知识库型回答可信度的底线。</p>
 */
@Component
public class CitationCollector {

    private final KnowledgeService knowledge;

    public CitationCollector(KnowledgeService knowledge) {
        this.knowledge = knowledge;
    }

    @EventListener
    public void onCitations(CitationsEvent event) {
        knowledge.saveCitations(event.runId(), event.sessionId(), event.userId(), event.items());
    }
}
