package com.aida.task.service;

import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.config.AidaProperties;
import com.aida.task.store.AgentTodoEntity;
import com.aida.task.store.AgentTodoMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 会话内任务清单的落库与读取（M2 §1）。
 *
 * <p>同步口径是"模型提交完整清单"：服务端按 (session_id, item_id) 对齐，
 * 清单里消失的条目**软删**而不是物理删除——用户回头翻历史时还能看到
 * "当时这一步被取消了"，而不是凭空消失。</p>
 */
@Service
public class TodoService {

    private static final Logger log = LoggerFactory.getLogger(TodoService.class);

    private static final Set<String> STATUSES =
            Set.of("PENDING", "IN_PROGRESS", "DONE", "CANCELLED");

    private final AgentTodoMapper mapper;
    private final SoftDeleteService softDelete;
    private final AidaProperties props;

    public TodoService(AgentTodoMapper mapper, SoftDeleteService softDelete, AidaProperties props) {
        this.mapper = mapper;
        this.softDelete = softDelete;
        this.props = props;
    }

    /**
     * 用模型提交的清单覆盖会话当前清单。
     *
     * @param items 每项至少含 id/title/status，可选 note
     */
    @Transactional
    public List<AgentTodoEntity> sync(String sessionId, String runId, List<Map<String, Object>> items) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        List<AgentTodoEntity> existing = mapper.selectList(Wrappers.<AgentTodoEntity>lambdaQuery()
                .eq(AgentTodoEntity::getSessionId, sessionId)
                .orderByAsc(AgentTodoEntity::getSeq));
        Map<String, AgentTodoEntity> byItem = new LinkedHashMap<>();
        for (AgentTodoEntity row : existing) {
            byItem.put(row.getItemId(), row);
        }

        Set<String> incoming = new HashSet<>();
        int seq = 0;
        int limit = Math.max(1, props.getTodo().getMaxItems());
        for (Map<String, Object> item : items == null ? List.<Map<String, Object>>of() : items) {
            if (seq >= limit) {
                break;
            }
            String itemId = text(item.get("id"));
            String title = text(item.get("title"));
            if (itemId.isBlank() || title.isBlank()) {
                continue;
            }
            incoming.add(itemId);
            String status = normalizeStatus(item.get("status"));
            String note = text(item.get("note"));
            AgentTodoEntity row = byItem.get(itemId);
            if (row == null) {
                mapper.insert(newRow(sessionId, runId, itemId, title, status, note, seq));
            } else {
                if (!equalsText(row.getTitle(), title) || !equalsText(row.getStatus(), status)
                        || !equalsText(row.getNote(), note) || !Integer.valueOf(seq).equals(row.getSeq())
                        || !equalsText(row.getRunId(), runId)) {
                    row.setTitle(title);
                    row.setStatus(status);
                    row.setNote(note);
                    row.setSeq(seq);
                    if (runId != null && !runId.isBlank()) {
                        row.setRunId(runId);
                    }
                    row.setUpdatedAt(now());
                    mapper.updateById(row);
                }
            }
            seq++;
        }

        for (AgentTodoEntity row : existing) {
            if (!incoming.contains(row.getItemId())) {
                softDelete.markDeleted(SoftDeleteTable.AGENT_TODO, row.getId(),
                        SoftDeleteService.SYSTEM_OPERATOR);
            }
        }
        log.info("任务清单已同步：session={} run={} 条目 {} 条", sessionId, runId, incoming.size());
        return list(sessionId);
    }

    public List<AgentTodoEntity> list(String sessionId) {
        return mapper.selectList(Wrappers.<AgentTodoEntity>lambdaQuery()
                .eq(AgentTodoEntity::getSessionId, sessionId)
                .orderByAsc(AgentTodoEntity::getSeq)
                .last("LIMIT " + Math.max(1, props.getTodo().getListLimit())));
    }

    /** 注入下一次 run 的初始清单（服务器重启后模型不会"忘了自己做到哪"）。 */
    public List<Map<String, Object>> activeItems(String sessionId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (AgentTodoEntity row : list(sessionId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.getItemId());
            item.put("title", row.getTitle());
            item.put("status", row.getStatus() == null ? "PENDING" : row.getStatus().toLowerCase(Locale.ROOT));
            if (row.getNote() != null && !row.getNote().isBlank()) {
                item.put("note", row.getNote());
            }
            items.add(item);
        }
        return items;
    }

    public Map<String, Object> view(AgentTodoEntity row) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", row.getItemId());
        map.put("title", row.getTitle());
        map.put("status", row.getStatus());
        map.put("note", row.getNote());
        map.put("seq", row.getSeq());
        map.put("runId", row.getRunId());
        map.put("updatedAt", row.getUpdatedAt());
        return map;
    }

    private AgentTodoEntity newRow(String sessionId, String runId, String itemId, String title,
                                   String status, String note, int seq) {
        LocalDateTime now = now();
        AgentTodoEntity row = new AgentTodoEntity();
        row.setId(Ulid.next());
        row.setSessionId(sessionId);
        row.setRunId(runId);
        row.setItemId(itemId.length() > 64 ? itemId.substring(0, 64) : itemId);
        row.setTitle(title.length() > 200 ? title.substring(0, 200) : title);
        row.setStatus(status);
        row.setNote(note.length() > 300 ? note.substring(0, 300) : note);
        row.setSeq(seq);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }

    private static String normalizeStatus(Object raw) {
        String text = text(raw).toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return STATUSES.contains(text) ? text : "PENDING";
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static boolean equalsText(String left, String right) {
        String a = left == null ? "" : left;
        String b = right == null ? "" : right;
        return a.equals(b);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
