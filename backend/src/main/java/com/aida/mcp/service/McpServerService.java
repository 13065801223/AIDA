package com.aida.mcp.service;

import com.aida.agent.AgentClient;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.mcp.domain.McpTemplate;
import com.aida.mcp.domain.McpTransport;
import com.aida.mcp.store.McpServerEntity;
import com.aida.mcp.store.McpServerMapper;
import com.aida.model.domain.CryptoService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * MCP 服务库（账号级）：增删改查、密钥加解密、随 run 下发、探测连接。
 *
 * <p>三条硬约束：</p>
 * <ol>
 *   <li><b>密钥只加密存</b>：{@code env_enc} / {@code headers_enc} 是 AES-GCM 密文，
 *       AAD 绑 {@code mcp:<id>}；接口只回"已配置/未配置"，明文只出现在下发给 agent 的
 *       payload 里（与模型 apiKey 的处理路径完全一致，ADR-0004）。</li>
 *   <li><b>server_key 创建后不可改</b>：它是工具名前缀 {@code mcp__<key>__<tool>} 的一段，
 *       改了会让历史 tool_call 与 perm_rule 全部对不上。</li>
 *   <li><b>白名单是数据不是代码</b>：{@code allow_tools} 落在行上，改完下一次判定就生效
 *       （原来在 {@code @Value} 里，改一次要重启后端）。</li>
 * </ol>
 */
@Service
public class McpServerService {

    private static final Logger log = LoggerFactory.getLogger(McpServerService.class);

    /** url / header 里的密钥占位符对应的伪环境变量名。 */
    public static final String KEY_PLACEHOLDER = "AIDA_MCP_KEY";
    private static final String PLACEHOLDER = "{key}";
    private static final int MAX_KEY_LEN = 32;

    private final McpServerMapper mapper;
    private final SoftDeleteService softDeleteService;
    private final CryptoService crypto;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AgentClient agentClient;

    private final int callTimeoutSec;
    private final int startTimeoutSec;

    public McpServerService(McpServerMapper mapper, SoftDeleteService softDeleteService,
                            CryptoService crypto, JdbcTemplate jdbc, ObjectMapper objectMapper,
                            AgentClient agentClient,
                            @Value("${aida.mcp.call-timeout-sec:60}") int callTimeoutSec,
                            @Value("${aida.mcp.start-timeout-sec:90}") int startTimeoutSec) {
        this.mapper = mapper;
        this.softDeleteService = softDeleteService;
        this.crypto = crypto;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.agentClient = agentClient;
        this.callTimeoutSec = callTimeoutSec;
        this.startTimeoutSec = startTimeoutSec;
    }

    // ------------------------------------------------------------------ 查询

    public List<McpServerEntity> list(String userId) {
        return mapper.selectList(Wrappers.<McpServerEntity>lambdaQuery()
                .eq(McpServerEntity::getUserId, userId)
                .orderByDesc(McpServerEntity::getCreatedAt));
    }

    /** 页面用：库里配置 + agent 的实时运行状态（按 server_key 对齐）。 */
    public List<Map<String, Object>> overview(String userId) {
        Map<String, Map<String, Object>> runtime = runtimeStatus();
        List<Map<String, Object>> views = new ArrayList<>();
        for (McpServerEntity row : list(userId)) {
            Map<String, Object> view = toView(row);
            Map<String, Object> live = runtime.get(row.getServerKey());
            view.put("running", live != null && Boolean.TRUE.equals(live.get("running")));
            view.put("liveTools", live == null ? 0 : live.get("tools"));
            view.put("pid", live == null ? null : live.get("pid"));
            view.put("restarts", live == null ? 0 : live.get("restarts"));
            views.add(view);
        }
        return views;
    }

    /** 免确认白名单（判定链用）：把该 server 的 allow_tools 拆成模式列表。 */
    public List<String> allowPatterns(String userId, String serverKey) {
        if (userId == null || serverKey == null || serverKey.isBlank()) {
            return List.of();
        }
        McpServerEntity row = mapper.selectOne(Wrappers.<McpServerEntity>lambdaQuery()
                .eq(McpServerEntity::getUserId, userId)
                .eq(McpServerEntity::getServerKey, serverKey)
                .last("LIMIT 1"));
        return row == null ? List.of() : splitPatterns(row.getAllowTools());
    }

    // ------------------------------------------------------------------ 写入

    public McpServerEntity create(String userId, McpDraft draft) {
        McpTemplate template = McpTemplate.parse(draft.templateKey());
        String displayName = blankTo(draft.displayName(), template.displayName());
        // 已知模板直接用模板 key（mcp__amap__* 比 mcp__mcp__* 好读得多）；
        // 中文显示名 slug 之后往往只剩一两个字母，靠它生成 key 会得到一堆 mcp。
        String fallbackKey = template == McpTemplate.CUSTOM ? slug(displayName, template) : template.key();
        String wanted = truncate(blankTo(draft.serverKey(), fallbackKey), MAX_KEY_LEN);
        // 活跃行撞 key 就加序号（表上没有唯一索引：软删会复活，唯一约束反而会挡住复活）
        String candidate = wanted;
        int suffix = 2;
        while (findActiveId(userId, candidate) != null) {
            candidate = truncate(wanted, MAX_KEY_LEN - 3) + "-" + suffix++;
        }
        wanted = candidate;

        // 同一个 key 曾经被软删过 → 复活那一行：id 与 key 都不变，历史 tool_call / perm_rule 仍然对得上
        String revivedId = findSoftDeletedId(userId, wanted);
        String id = revivedId != null ? revivedId : Ulid.next();

        McpServerEntity entity = new McpServerEntity();
        entity.setId(id);
        entity.setUserId(userId);
        entity.setServerKey(wanted);
        // 显示名在这里落；applyDraft 只处理"可变字段"，别把必填项漏在它之外
        entity.setDisplayName(displayName);
        applyDraft(entity, template, draft, id, false);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setToolsJson(null);
        entity.setLastStatus(Boolean.FALSE.equals(entity.getEnabled()) ? "DISABLED" : "UNKNOWN");
        entity.setLastError("");
        entity.setDelStatus(0);
        entity.setDelBy(null);

        if (revivedId != null) {
            // 复活要显式清 del_status：MyBatis-Plus 的 updateById 不会碰逻辑删除列
            jdbc.update("UPDATE mcp_server SET del_status = 0, del_by = NULL, enabled = ?, "
                            + "display_name = ?, template_key = ?, transport = ?, command = ?, args_json = ?, "
                            + "url = ?, env_enc = ?, headers_enc = ?, allow_tools = ?, tools_json = NULL, "
                            + "last_status = ?, last_error = '', last_probe_at = NULL, updated_at = ? "
                            + "WHERE id = ?",
                    entity.getEnabled(), entity.getDisplayName(), entity.getTemplateKey(),
                    entity.getTransport(), entity.getCommand(), entity.getArgsJson(), entity.getUrl(),
                    entity.getEnvEnc(), entity.getHeadersEnc(), entity.getAllowTools(),
                    entity.getLastStatus(), now, id);
            log.info("MCP 服务已复活：user={} key={}", userId, wanted);
            return mapper.selectById(id);
        }

        mapper.insert(entity);
        log.info("MCP 服务已创建：user={} key={} transport={}", userId, wanted, entity.getTransport());
        return entity;
    }

    /**
     * 更新。密钥字段的语义是"三态"：
     * <ul>
     *   <li>{@code apiKey} 为 null → 保持原密钥；</li>
     *   <li>空串 → 清空密钥；</li>
     *   <li>有值 → 重新加密覆盖。</li>
     * </ul>
     * 这样界面不必每次把 Key 回填到输入框（也回填不了，接口不返回明文）。
     */
    public McpServerEntity update(String userId, String id, McpDraft draft) {
        McpServerEntity entity = require(userId, id);
        McpTemplate previous = McpTemplate.parse(entity.getTemplateKey());
        McpTemplate template = McpTemplate.parse(
                draft.templateKey() == null ? entity.getTemplateKey() : draft.templateKey());

        // 部分更新语义：null = 保持原值。先把"没传的字段"用当前行补上，
        // 否则 applyDraft 会拿模板默认值把它们覆盖掉（比如把自定义 command 重置回 npx）。
        McpDraft merged = new McpDraft(
                draft.displayName() != null && !draft.displayName().isBlank()
                        ? draft.displayName().trim() : entity.getDisplayName(),
                entity.getServerKey(),
                template.key(),
                draft.transport() == null || draft.transport().isBlank()
                        ? entity.getTransport() : draft.transport(),
                draft.command() == null ? entity.getCommand() : draft.command(),
                draft.args() == null ? readArgs(entity.getArgsJson()) : draft.args(),
                draft.url() == null ? entity.getUrl() : draft.url(),
                draft.apiKey(), draft.env(), draft.headers(),
                draft.allowTools() == null ? entity.getAllowTools() : draft.allowTools(),
                draft.enabled() == null ? entity.getEnabled() : draft.enabled());
        applyDraft(entity, previous, template, merged, id);
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(entity);
        log.info("MCP 服务已更新：key={} transport={}", entity.getServerKey(), entity.getTransport());
        return entity;
    }

    public McpServerEntity setEnabled(String userId, String id, boolean enabled) {
        McpServerEntity entity = require(userId, id);
        entity.setEnabled(enabled);
        entity.setLastStatus(enabled ? "UNKNOWN" : "DISABLED");
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(entity);
        return entity;
    }

    public McpServerEntity setAllowTools(String userId, String id, String allowTools) {
        McpServerEntity entity = require(userId, id);
        entity.setAllowTools(normalizeAllowTools(allowTools));
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(entity);
        return entity;
    }

    public void remove(String userId, String id, String operator) {
        McpServerEntity entity = require(userId, id);
        softDeleteService.markDeleted(SoftDeleteTable.MCP_SERVER, id, operator);
        log.info("MCP 服务已软删：key={}", entity.getServerKey());
    }

    // ------------------------------------------------------------------ 探测 / 下发

    /**
     * 测试连接：让 agent 起一次临时客户端，拉 tools/list。
     *
     * <p>同步等待（最长 {@code startTimeoutSec} + 若干秒）：用户在界面上点了"测试"，
     * 就该当场看到结果，而不是过一会儿刷新列表。</p>
     */
    public Map<String, Object> probe(String userId, String id) {
        McpServerEntity entity = require(userId, id);
        Map<String, Object> spec = resolved(entity);
        spec.remove("id");
        Map<String, Object> result;
        try {
            result = agentClient.mcpProbe(spec);
        } catch (RuntimeException ex) {
            entity.setLastStatus("DOWN");
            entity.setLastError(truncate(ex.getMessage(), 480));
            entity.setLastProbeAt(LocalDateTime.now(ZoneOffset.UTC));
            mapper.updateById(entity);
            throw ex;
        }
        boolean ok = Boolean.TRUE.equals(result.get("ok"));
        List<Map<String, Object>> tools = asList(result.get("tools"));
        entity.setLastStatus(ok ? "UP" : "DOWN");
        entity.setLastError(ok ? "" : truncate(String.valueOf(result.get("error")), 480));
        entity.setLastProbeAt(LocalDateTime.now(ZoneOffset.UTC));
        entity.setToolsJson(tools.isEmpty() ? null : toJson(tools));
        if (ok) {
            entity.setEnabled(true);
        }
        mapper.updateById(entity);
        log.info("MCP 探测：key={} ok={} tools={}", entity.getServerKey(), ok, tools.size());
        return Map.of("ok", ok, "tools", tools,
                "error", entity.getLastError(), "status", entity.getLastStatus());
    }

    /**
     * 一次 run 的下发内容（密钥在此解密，明文只存在于这一次请求的内存里）。
     *
     * <p>解密失败（换过主密钥 / 换过机器）时跳过该服务并告警，不能让整轮 run 挂掉。</p>
     */
    public List<Map<String, Object>> payloadForRun(String userId) {
        List<Map<String, Object>> payload = new ArrayList<>();
        for (McpServerEntity row : list(userId)) {
            if (!Boolean.TRUE.equals(row.getEnabled())) {
                continue;
            }
            try {
                payload.add(resolved(row));
            } catch (RuntimeException ex) {
                log.warn("MCP 服务密钥解密失败，本轮跳过：key={} err={}", row.getServerKey(), ex.toString());
            }
        }
        return payload;
    }

    /** 解析成 agent 可用的最小结构：env/headers 已解密，{key} 已替换。 */
    private Map<String, Object> resolved(McpServerEntity row) {
        Map<String, String> env = readSecrets(row.getEnvEnc(), row.getId());
        String key = env.remove(KEY_PLACEHOLDER);
        String url = row.getUrl() == null ? "" : row.getUrl();
        if (key != null && !key.isEmpty()) {
            url = url.replace(PLACEHOLDER, key);
        }
        Map<String, String> headers = readSecrets(row.getHeadersEnc(), row.getId());
        if (key != null && !key.isEmpty() && !headers.isEmpty()) {
            Map<String, String> replaced = new LinkedHashMap<>();
            headers.forEach((name, value) -> replaced.put(name,
                    value == null ? "" : value.replace(PLACEHOLDER, key)));
            headers = replaced;
        }

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("id", row.getId());
        spec.put("key", row.getServerKey());
        spec.put("name", blankTo(row.getDisplayName(), row.getServerKey()));
        spec.put("transport", McpTransport.parse(row.getTransport()).value());
        spec.put("command", row.getCommand() == null ? "" : row.getCommand());
        spec.put("args", readArgs(row.getArgsJson()));
        spec.put("url", url);
        spec.put("env", env);
        spec.put("headers", headers);
        spec.put("allowTools", splitPatterns(row.getAllowTools()));
        spec.put("timeoutSec", callTimeoutSec);
        spec.put("startTimeoutSec", startTimeoutSec);
        return spec;
    }

    // ------------------------------------------------------------------ 内部

    private void applyDraft(McpServerEntity entity, McpTemplate template, McpDraft draft, String id,
                            boolean creating) {
        applyDraft(entity, McpTemplate.CUSTOM, template, draft, id);
    }

    private void applyDraft(McpServerEntity entity, McpTemplate previous, McpTemplate template,
                            McpDraft draft, String id) {
        McpTransport transport = draft.transport() == null || draft.transport().isBlank()
                ? template.transport()
                : McpTransport.parse(draft.transport());
        entity.setTransport(transport.value());
        entity.setTemplateKey(template.key());

        String command = blankTo(draft.command(), template.command());
        entity.setCommand(truncate(command, 200));
        List<String> args = draft.args() == null || draft.args().isEmpty()
                ? template.args() : draft.args();
        entity.setArgsJson(args.isEmpty() ? null : toJson(args));

        String url = blankTo(draft.url(), template.url());
        entity.setUrl(truncate(url, 500));

        if (draft.allowTools() != null) {
            entity.setAllowTools(normalizeAllowTools(draft.allowTools()));
        } else if (entity.getAllowTools() == null) {
            entity.setAllowTools("");
        }
        if (draft.enabled() != null) {
            entity.setEnabled(draft.enabled());
            if (!draft.enabled()) {
                entity.setLastStatus("DISABLED");
            }
        } else if (entity.getEnabled() == null) {
            entity.setEnabled(true);
        }

        applySecrets(entity, previous, template, draft, id);
    }

    /**
     * 把 apiKey / env / headers 归类进两个密文列。
     *
     * <p>三态语义：{@code null}=保持不变，空串=清空，有值=覆盖。
     * Key 的"旧值"要同时从占位符和旧模板的 secretName 里找——用户可能只是换了个模板，
     * 不该被要求重新粘一次 Key。</p>
     */
    private void applySecrets(McpServerEntity entity, McpTemplate previous, McpTemplate template,
                              McpDraft draft, String id) {
        if (draft.apiKey() == null && draft.env() == null && draft.headers() == null) {
            return;
        }
        Map<String, String> env = draft.env() != null ? new LinkedHashMap<>(draft.env())
                : readSecrets(entity.getEnvEnc(), id);
        Map<String, String> headers = draft.headers() != null ? new LinkedHashMap<>(draft.headers())
                : readSecrets(entity.getHeadersEnc(), id);

        String oldKey = env.get(KEY_PLACEHOLDER);
        if ((oldKey == null || oldKey.isEmpty()) && previous.authMode() == McpTemplate.AuthMode.ENV
                && previous.secretName() != null && !previous.secretName().isBlank()) {
            oldKey = env.get(previous.secretName());
        }

        // 清掉所有可能的旧位置：换模板时不能把 Key 留在旧变量名下（那个变量没人读了）
        env.remove(KEY_PLACEHOLDER);
        for (McpTemplate item : McpTemplate.values()) {
            if (item.authMode() == McpTemplate.AuthMode.ENV
                    && item.secretName() != null && !item.secretName().isBlank()) {
                env.remove(item.secretName());
            }
        }

        String effectiveKey = draft.apiKey() != null ? draft.apiKey().trim() : oldKey;
        if (effectiveKey != null && !effectiveKey.isEmpty()) {
            switch (template.authMode()) {
                case ENV -> env.put(template.secretName(), effectiveKey);
                case URL, HEADER -> env.put(KEY_PLACEHOLDER, effectiveKey);
                case NONE -> log.warn("模板 {} 不需要 API Key，本次输入已忽略", template.key());
            }
        }

        entity.setEnvEnc(env.isEmpty() ? null : encrypt(env, id));
        entity.setHeadersEnc(headers.isEmpty() ? null : encrypt(headers, id));
    }

    /**
     * 找一条同 key 的软删记录（只能走原生 SQL：{@code @TableLogic} 会把软删行过滤掉）。
     *
     * <p>条件里直接写 {@code del_status = 1} 而不是取出值再判断：MySQL 驱动会把
     * {@code TINYINT(1)} 映射成 Boolean，拿 {@code String.valueOf(...)} 比 "1" 永远不成立——
     * 这个坑踩过一次（复活失效、同 key 堆了三条记录）。</p>
     */
    private String findSoftDeletedId(String userId, String serverKey) {
        List<String> ids = jdbc.queryForList(
                "SELECT id FROM mcp_server WHERE user_id = ? AND server_key = ? AND del_status = 1 "
                        + "ORDER BY created_at DESC LIMIT 1", String.class, userId, serverKey);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** 活着的同 key 行（含 enabled=false，但不含软删）。 */
    private String findActiveId(String userId, String serverKey) {
        McpServerEntity row = mapper.selectOne(Wrappers.<McpServerEntity>lambdaQuery()
                .eq(McpServerEntity::getUserId, userId)
                .eq(McpServerEntity::getServerKey, serverKey)
                .last("LIMIT 1"));
        return row == null ? null : row.getId();
    }

    private McpServerEntity require(String userId, String id) {
        McpServerEntity entity = mapper.selectById(id);
        if (entity == null || !entity.getUserId().equals(userId)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "MCP 服务不存在");
        }
        return entity;
    }

    private Map<String, Map<String, Object>> runtimeStatus() {
        Map<String, Map<String, Object>> map = new LinkedHashMap<>();
        Map<String, Object> status = agentClient.mcpStatus();
        Object servers = status.get("servers");
        if (servers instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> row && row.get("name") != null) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> typed = (Map<String, Object>) row;
                    map.put(String.valueOf(row.get("name")), typed);
                }
            }
        }
        return map;
    }

    public Map<String, Object> toView(McpServerEntity row) {
        List<Map<String, Object>> tools = asList(parseJson(row.getToolsJson()));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.getId());
        view.put("serverKey", row.getServerKey());
        view.put("displayName", row.getDisplayName());
        view.put("templateKey", row.getTemplateKey());
        view.put("transport", row.getTransport());
        view.put("command", row.getCommand());
        view.put("args", readArgs(row.getArgsJson()));
        view.put("url", row.getUrl());
        view.put("hasSecret", row.getEnvEnc() != null || row.getHeadersEnc() != null);
        view.put("allowTools", splitPatterns(row.getAllowTools()));
        view.put("tools", tools);
        view.put("enabled", Boolean.TRUE.equals(row.getEnabled()));
        view.put("lastStatus", row.getLastStatus());
        view.put("lastError", row.getLastError());
        view.put("lastProbeAt", row.getLastProbeAt());
        view.put("createdAt", row.getCreatedAt());
        return view;
    }

    private String encrypt(Map<String, String> values, String id) {
        return crypto.encrypt(toJson(values), "mcp:" + id);
    }

    private Map<String, String> readSecrets(String encoded, String id) {
        if (encoded == null || encoded.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, String> parsed = objectMapper.readValue(crypto.decrypt(encoded, "mcp:" + id),
                    new TypeReference<Map<String, String>>() {
                    });
            return parsed == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parsed);
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "MCP 密钥解析失败");
        }
    }

    public List<String> splitPatterns(String raw) {
        List<String> values = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return values;
        }
        for (String item : raw.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }

    private String normalizeAllowTools(String raw) {
        return truncate(String.join(",", splitPatterns(raw)), 1000);
    }

    private List<String> readArgs(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> args = objectMapper.readValue(json, new TypeReference<List<String>>() {
            });
            return args == null ? List.of() : args;
        } catch (Exception ex) {
            log.warn("MCP args_json 解析失败，按空处理：{}", ex.toString());
            return List.of();
        }
    }

    private Object parseJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {
            });
        } catch (Exception ex) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asList(Object value) {
        if (value instanceof List<?> list) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    rows.add((Map<String, Object>) map);
                }
            }
            return rows;
        }
        return List.of();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "MCP 配置序列化失败");
        }
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? (fallback == null ? "" : fallback) : value.trim();
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** server_key：只留字母数字下划线连字符，小写；空则按模板 key 兜底。 */
    private static String slug(String displayName, McpTemplate template) {
        String source = displayName == null || displayName.isBlank() ? template.key() : displayName;
        StringBuilder builder = new StringBuilder();
        for (char ch : source.toLowerCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetterOrDigit(ch) && ch < 128) {
                builder.append(ch);
            } else if (ch == '-' || ch == '_') {
                builder.append(ch);
            } else if (Character.isWhitespace(ch)) {
                builder.append('-');
            }
        }
        String slug = builder.toString().replaceAll("-{2,}", "-");
        slug = slug.replaceAll("^-+|-+$", "");
        if (slug.isEmpty()) {
            slug = template.key();
        }
        return slug;
    }

    /** 创建/更新的入参（null 与空串语义不同，见 {@link #update}）。 */
    public record McpDraft(String displayName, String serverKey, String templateKey, String transport,
                           String command, List<String> args, String url, String apiKey,
                           Map<String, String> env, Map<String, String> headers,
                           String allowTools, Boolean enabled) {
    }

    /** 供其它 feature 只读工具是否存在：{@code mcp__<key>__<tool>} → key。 */
    public static Optional<String> serverKeyOf(String toolName) {
        if (toolName == null || !toolName.startsWith("mcp__")) {
            return Optional.empty();
        }
        String body = toolName.substring("mcp__".length());
        int index = body.lastIndexOf("__");
        if (index <= 0) {
            return Optional.empty();
        }
        return Optional.of(body.substring(0, index));
    }
}
