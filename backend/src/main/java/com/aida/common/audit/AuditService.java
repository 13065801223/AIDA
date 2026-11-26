package com.aida.common.audit;

import com.aida.common.TraceIdHolder;
import com.aida.common.Ulid;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

/**
 * 审计入口（SPEC §8.3：登录、审批、工具执行、配置变更全落 audit_log）。
 *
 * <p>只写不读、只增不删：审计的价值在于"事后能查"，任何删除接口都是自毁证据。
 * detail 里禁止出现密钥/令牌/正文（调用方自己保证，这里只做长度截断）。</p>
 */
@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private static final int DETAIL_LIMIT = 2000;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AuditService(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void record(String userId, String action, String target, Map<String, Object> detail) {
        record(userId, action, target, detail, "", TraceIdHolder.current());
    }

    public void record(String userId, String action, String target, Map<String, Object> detail,
                       String ip, String traceId) {
        String json;
        try {
            json = detail == null ? null : objectMapper.writeValueAsString(detail);
        } catch (Exception ex) {
            json = "{\"error\":\"detail serialization failed\"}";
        }
        if (json != null && json.length() > DETAIL_LIMIT) {
            json = json.substring(0, DETAIL_LIMIT);
        }
        Map<String, Object> params = new HashMap<>(8);
        params.put("id", Ulid.next());
        params.put("userId", userId);
        params.put("action", action);
        params.put("target", target == null ? "" : target);
        params.put("detail", json);
        params.put("ip", ip == null ? "" : ip);
        params.put("traceId", traceId == null ? "" : traceId);
        params.put("createdAt", LocalDateTime.now(ZoneOffset.UTC));
        try {
            jdbc.update("INSERT INTO audit_log(id, user_id, action, target, detail, ip, trace_id, created_at) "
                    + "VALUES (:id, :userId, :action, :target, :detail, :ip, :traceId, :createdAt)", params);
        } catch (RuntimeException ex) {
            // 审计写失败不能阻塞主流程，但必须留痕
            log.error("审计写入失败：action={} target={} err={}", action, target, ex.toString());
        }
    }
}
