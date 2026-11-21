package com.aida.knowledge.service;

import com.aida.common.Ulid;
import com.aida.knowledge.store.AgentMemoryEntity;
import com.aida.knowledge.store.AgentMemoryMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 长期记忆的元数据（M3）。
 *
 * <p>抽取与去重都在 agent 侧（它拿得到 embedding 与向量库），这里只存
 * "用户记住了什么、被用过几次"。命中计数放数据库而不是向量 payload，
 * 因为"哪条记忆该淘汰"必须能一条 SQL 查出来。</p>
 */
@Service
public class MemoryService {

    private static final Logger log = LoggerFactory.getLogger(MemoryService.class);

    private static final Set<String> KINDS = Set.of("FACT", "PREFERENCE", "EVENT");
    private static final int MAX_CONTENT = 1000;

    private final AgentMemoryMapper mapper;

    public MemoryService(AgentMemoryMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 落一批记忆（0~3 条）。id 由 agent 生成并同时作为向量 point id，
     * 所以重投同一批不会插出重复行。
     *
     * @return 实际新增条数
     */
    @Transactional
    public int save(String userId, String sessionId, String runId, List<Map<String, Object>> items) {
        if (userId == null || userId.isBlank() || items == null || items.isEmpty()) {
            return 0;
        }
        int inserted = 0;
        for (Map<String, Object> item : items) {
            String content = text(item.get("content"));
            if (content.isBlank()) {
                continue;
            }
            String id = text(item.get("id"));
            if (id.isBlank()) {
                id = Ulid.next();
            }
            if (mapper.selectById(id) != null) {
                continue;
            }
            AgentMemoryEntity row = new AgentMemoryEntity();
            row.setId(id.length() > 26 ? id.substring(0, 26) : id);
            row.setUserId(userId);
            row.setKind(normalizeKind(item.get("kind")));
            row.setContent(content.length() > MAX_CONTENT ? content.substring(0, MAX_CONTENT) : content);
            row.setSourceSessionId(blankToNull(sessionId));
            row.setSourceRunId(blankToNull(runId));
            row.setVectorId(blankToNull(text(item.get("vectorId"))));
            row.setHits(0);
            row.setCreatedAt(now());
            row.setUpdatedAt(now());
            mapper.insert(row);
            inserted++;
        }
        if (inserted > 0) {
            log.info("记忆已沉淀：user={} run={} 新增 {} 条", userId, runId, inserted);
        }
        return inserted;
    }

    /** 召回后累加命中：淘汰策略按"用得少 + 最久没用"排序。 */
    public void hit(String memoryId) {
        AgentMemoryEntity row = mapper.selectById(memoryId);
        if (row == null) {
            return;
        }
        AgentMemoryEntity update = new AgentMemoryEntity();
        update.setId(row.getId());
        update.setHits((row.getHits() == null ? 0 : row.getHits()) + 1);
        update.setLastHitAt(now());
        update.setUpdatedAt(now());
        mapper.updateById(update);
    }

    public List<Map<String, Object>> list(String userId, int limit) {
        List<AgentMemoryEntity> rows = mapper.selectList(Wrappers.<AgentMemoryEntity>lambdaQuery()
                .eq(AgentMemoryEntity::getUserId, userId)
                .orderByDesc(AgentMemoryEntity::getCreatedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 500))));
        List<Map<String, Object>> views = new ArrayList<>(rows.size());
        for (AgentMemoryEntity row : rows) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", row.getId());
            view.put("kind", row.getKind());
            view.put("content", row.getContent());
            view.put("hits", row.getHits());
            view.put("lastHitAt", row.getLastHitAt());
            view.put("createdAt", row.getCreatedAt());
            views.add(view);
        }
        return views;
    }

    public long count(String userId) {
        return mapper.selectCount(Wrappers.<AgentMemoryEntity>lambdaQuery()
                .eq(AgentMemoryEntity::getUserId, userId));
    }

    private static String normalizeKind(Object raw) {
        String text = text(raw).toUpperCase(Locale.ROOT);
        return KINDS.contains(text) ? text : "FACT";
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
