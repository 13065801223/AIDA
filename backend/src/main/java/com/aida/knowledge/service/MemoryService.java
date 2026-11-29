package com.aida.knowledge.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.OwnershipGuard;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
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
    private final SoftDeleteService softDeleteService;

    public MemoryService(AgentMemoryMapper mapper, SoftDeleteService softDeleteService) {
        this.mapper = mapper;
        this.softDeleteService = softDeleteService;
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
        return list(userId, null, null, limit, 0);
    }

    /**
     * 记忆列表（M5-P3 界面）：可按类型过滤、按内容模糊搜索，pin 的排前面。
     *
     * <p>搜索用 LIKE 而不是向量检索：用户要找的是"我记得有这句话"，
     * 逐字匹配比语义相似更符合直觉，也不必先算 embedding（打开页面就出结果）。</p>
     */
    public List<Map<String, Object>> list(String userId, String kind, String query, int limit, int offset) {
        String normalizedKind = kind == null || kind.isBlank() || "ALL".equalsIgnoreCase(kind)
                ? null : normalizeKind(kind);
        var wrapper = Wrappers.<AgentMemoryEntity>lambdaQuery()
                .eq(AgentMemoryEntity::getUserId, userId);
        if (normalizedKind != null) {
            wrapper.eq(AgentMemoryEntity::getKind, normalizedKind);
        }
        if (query != null && !query.isBlank()) {
            wrapper.like(AgentMemoryEntity::getContent, query.trim());
        }
        wrapper.orderByDesc(AgentMemoryEntity::getPinned)
                .orderByDesc(AgentMemoryEntity::getCreatedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 500))
                        + " OFFSET " + Math.max(0, offset));
        List<AgentMemoryEntity> rows = mapper.selectList(wrapper);
        List<Map<String, Object>> views = new ArrayList<>(rows.size());
        for (AgentMemoryEntity row : rows) {
            views.add(toView(row));
        }
        return views;
    }

    public long count(String userId) {
        return mapper.selectCount(Wrappers.<AgentMemoryEntity>lambdaQuery()
                .eq(AgentMemoryEntity::getUserId, userId));
    }

    /** 按类型计数（界面分组表头），顺带给出 pin 数量。 */
    public Map<String, Object> stats(String userId) {
        Map<String, Long> byKind = new LinkedHashMap<>();
        for (String kind : new String[]{"FACT", "PREFERENCE", "EVENT"}) {
            byKind.put(kind, mapper.selectCount(Wrappers.<AgentMemoryEntity>lambdaQuery()
                    .eq(AgentMemoryEntity::getUserId, userId)
                    .eq(AgentMemoryEntity::getKind, kind)));
        }
        long pinned = mapper.selectCount(Wrappers.<AgentMemoryEntity>lambdaQuery()
                .eq(AgentMemoryEntity::getUserId, userId)
                .eq(AgentMemoryEntity::getPinned, true));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("total", byKind.values().stream().mapToLong(Long::longValue).sum());
        view.put("byKind", byKind);
        view.put("pinned", pinned);
        return view;
    }

    /** 固定/取消固定。跨用户 403；pin 之后 agent 的淘汰逻辑会跳过它。 */
    public Map<String, Object> pin(String userId, String memoryId, boolean pinned) {
        AgentMemoryEntity row = requireOwned(userId, memoryId);
        AgentMemoryEntity update = new AgentMemoryEntity();
        update.setId(row.getId());
        update.setPinned(pinned);
        update.setPinnedAt(pinned ? now() : null);
        update.setUpdatedAt(now());
        mapper.updateById(update);
        log.info("记忆{}：id={} user={}", pinned ? "已固定" : "已取消固定", memoryId, userId);
        return toView(mapper.selectById(memoryId));
    }

    /**
     * 删除（软删）。返回被删行，调用方据此清理向量。
     *
     * <p>为什么把"清向量"留给调用方：{@link MemoryService} 不该依赖 agent 客户端，
     * 否则单测必须起一个假的 HTTP 服务才能测删除。</p>
     */
    public AgentMemoryEntity delete(String userId, String memoryId, String operator) {
        AgentMemoryEntity row = requireOwned(userId, memoryId);
        softDeleteService.markDeleted(SoftDeleteTable.AGENT_MEMORY, memoryId, operator);
        log.info("记忆已软删：id={} user={}", memoryId, userId);
        return row;
    }

    /** 未删除且 pin 住的记忆 id（agent 淘汰时排除用）。 */
    public List<String> pinnedIds(String userId) {
        return mapper.selectList(Wrappers.<AgentMemoryEntity>lambdaQuery()
                        .select(AgentMemoryEntity::getId)
                        .eq(AgentMemoryEntity::getUserId, userId)
                        .eq(AgentMemoryEntity::getPinned, true))
                .stream().map(AgentMemoryEntity::getId).toList();
    }

    private AgentMemoryEntity requireOwned(String userId, String memoryId) {
        AgentMemoryEntity row = mapper.selectById(memoryId);
        if (row == null) {
            throw new BizException(ErrorCode.KB_CHUNK_NOT_FOUND, "记忆不存在或已删除");
        }
        OwnershipGuard.check(userId, row.getUserId(), "记忆");
        return row;
    }

    private Map<String, Object> toView(AgentMemoryEntity row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.getId());
        view.put("kind", row.getKind());
        view.put("content", row.getContent());
        view.put("hits", row.getHits());
        view.put("lastHitAt", row.getLastHitAt());
        view.put("createdAt", row.getCreatedAt());
        view.put("pinned", Boolean.TRUE.equals(row.getPinned()));
        view.put("pinnedAt", row.getPinnedAt());
        view.put("sourceSessionId", row.getSourceSessionId());
        return view;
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
