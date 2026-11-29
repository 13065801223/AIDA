package com.aida.knowledge.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.OwnershipGuard;
import com.aida.common.Ulid;
import com.aida.knowledge.store.CompactionEventEntity;
import com.aida.knowledge.store.CompactionEventMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 上下文压缩事件（M5-P3）：把"模型看到的历史被砍了多少"变成可查的记录。
 *
 * <p>数据来源是 agent 在压缩发生时发的 {@code compact} 事件——它知道第几层、
 * 丢了几条、压缩前后 token 各是多少；Java 只负责落库与查询，不重算。
 * 重算会得到"另一份真相"，与 agent 实际发出去的消息对不上。</p>
 */
@Service
public class CompactionEventService {

    private static final Logger log = LoggerFactory.getLogger(CompactionEventService.class);

    private static final int MAX_DROPPED = 20;

    private final CompactionEventMapper mapper;
    private final ObjectMapper objectMapper;

    public CompactionEventService(CompactionEventMapper mapper, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.objectMapper = objectMapper;
    }

    /** 记录一次压缩；字段缺失一律按 0/空处理——压缩是旁路，不能因为它失败而打断 run。 */
    public void record(String runId, String sessionId, String userId, Map<String, Object> data) {
        if (runId == null || runId.isBlank()) {
            return;
        }
        try {
            CompactionEventEntity entity = new CompactionEventEntity();
            entity.setId(Ulid.next());
            entity.setUserId(userId == null ? "" : userId);
            entity.setSessionId(blankToNull(sessionId));
            entity.setRunId(runId);
            entity.setLayer(intOf(data.get("layer")));
            entity.setTriggerReason(text(data.get("trigger"), "TOKEN_RATIO"));
            entity.setBeforeMessages(intOf(data.get("beforeMessages")));
            entity.setAfterMessages(intOf(data.get("afterMessages")));
            entity.setDroppedMessages(intOf(data.get("droppedMessages")));
            entity.setTokensBefore(intOf(data.get("tokensBefore")));
            entity.setTokensAfter(intOf(data.get("tokensAfter")));
            entity.setWindowTokens(intOf(data.get("windowTokens")));
            entity.setTranscriptPath(text(data.get("transcriptPath"), ""));
            entity.setDroppedJson(writeJson(limitDropped(data.get("dropped"))));
            entity.setTaskCard(writeJson(data.get("taskCard")));
            entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            mapper.insert(entity);
        } catch (RuntimeException ex) {
            log.warn("压缩事件落库失败（不影响 run）：run={} err={}", runId, ex.toString());
        }
    }

    public List<Map<String, Object>> list(String userId, String sessionId, int limit, int offset) {
        var wrapper = Wrappers.<CompactionEventEntity>lambdaQuery()
                .eq(CompactionEventEntity::getUserId, userId);
        if (sessionId != null && !sessionId.isBlank()) {
            wrapper.eq(CompactionEventEntity::getSessionId, sessionId);
        }
        wrapper.orderByDesc(CompactionEventEntity::getCreatedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 200)) + " OFFSET " + Math.max(0, offset));
        List<CompactionEventEntity> rows = mapper.selectList(wrapper);
        List<Map<String, Object>> views = new ArrayList<>(rows.size());
        for (CompactionEventEntity row : rows) {
            views.add(toView(row, false));
        }
        return views;
    }

    public Map<String, Object> get(String userId, String id) {
        CompactionEventEntity row = mapper.selectById(id);
        if (row == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "压缩记录不存在");
        }
        OwnershipGuard.check(userId, row.getUserId(), "压缩记录");
        return toView(row, true);
    }

    // ------------------------------------------------------------------ 转换

    private Map<String, Object> toView(CompactionEventEntity row, boolean detail) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.getId());
        view.put("sessionId", row.getSessionId());
        view.put("runId", row.getRunId());
        view.put("layer", row.getLayer());
        view.put("layerName", layerName(row.getLayer()));
        view.put("trigger", row.getTriggerReason());
        view.put("beforeMessages", row.getBeforeMessages());
        view.put("afterMessages", row.getAfterMessages());
        view.put("droppedMessages", row.getDroppedMessages());
        view.put("tokensBefore", row.getTokensBefore());
        view.put("tokensAfter", row.getTokensAfter());
        view.put("windowTokens", row.getWindowTokens());
        view.put("createdAt", row.getCreatedAt());
        if (detail) {
            view.put("transcriptPath", row.getTranscriptPath());
            view.put("dropped", readJson(row.getDroppedJson()));
            view.put("taskCard", readJson(row.getTaskCard()));
        }
        return view;
    }

    private static String layerName(Integer layer) {
        if (layer == null) {
            return "未知";
        }
        return switch (layer) {
            case 1 -> "结果落盘";
            case 2 -> "中段归档";
            case 3 -> "旧结果微压缩";
            case 4 -> "模型总结";
            default -> "第 " + layer + " 层";
        };
    }

    /** 只留 role + 前 120 字：详情页要"知道丢了什么"，但不该把完整历史再存一遍。 */
    private static List<Map<String, Object>> limitDropped(Object raw) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return result;
        }
        for (Object item : list) {
            if (result.size() >= MAX_DROPPED) {
                break;
            }
            if (item instanceof Map<?, ?> map) {
                Object roleRaw = map.get("role");
                Object previewRaw = map.get("preview");
                String role = roleRaw == null ? "" : String.valueOf(roleRaw);
                String preview = previewRaw == null ? "" : String.valueOf(previewRaw);
                if (preview.length() > 120) {
                    preview = preview.substring(0, 120) + "…";
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("role", role);
                entry.put("preview", preview);
                result.add(entry);
            }
        }
        return result;
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return null;
        }
    }

    private Object readJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Object>() {
            });
        } catch (Exception ex) {
            return json;
        }
    }

    private static String text(Object value, String fallback) {
        String result = value == null ? "" : String.valueOf(value).trim();
        return result.isBlank() ? fallback : result;
    }

    private static int intOf(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? 0 : (int) Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
