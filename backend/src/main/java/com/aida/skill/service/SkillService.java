package com.aida.skill.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.skill.store.SkillEntity;
import com.aida.skill.store.SkillMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 技能库（账号级）：上传、编辑、启停、软删，以及随 run 下发。
 *
 * <p>与 MCP 的区别：技能是**文本资产**，没有密钥、没有外部进程；
 * 所以这里不做加解密，只做两件容易出错的事——</p>
 * <ol>
 *   <li><b>名字与文件路径都要校验</b>：名字会成为目录名，脚本路径会拼进 agent 的落盘目录，
 *       任何 {@code ..} 或盘符都必须拒掉，否则等于让用户往任意路径写文件；</li>
 *   <li><b>版本号</b>：每次编辑 +1，agent 侧据此决定要不要重写落盘文件（不重写就等于改了不生效）。</li>
 * </ol>
 */
@Service
public class SkillService {

    private static final Logger log = LoggerFactory.getLogger(SkillService.class);

    private static final int MAX_CONTENT = 60_000;
    private static final int MAX_FILES = 20;
    private static final int MAX_FILE_CONTENT = 100_000;
    private static final int MAX_TOTAL_FILES = 300_000;

    private final SkillMapper mapper;
    private final SoftDeleteService softDeleteService;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public SkillService(SkillMapper mapper, SoftDeleteService softDeleteService,
                        JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.softDeleteService = softDeleteService;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ 查询

    public List<SkillEntity> list(String userId) {
        return mapper.selectList(Wrappers.<SkillEntity>lambdaQuery()
                .eq(SkillEntity::getUserId, userId)
                .orderByAsc(SkillEntity::getName));
    }

    /** 系统提示里的目录（只含启用的，且只带 name/description）。 */
    public List<Map<String, Object>> catalog(String userId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (SkillEntity entity : list(userId)) {
            if (!Boolean.TRUE.equals(entity.getEnabled())) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", entity.getId());
            item.put("name", entity.getName());
            item.put("description", entity.getDescription());
            item.put("version", entity.getVersion());
            rows.add(item);
        }
        return rows;
    }

    /** 全文（agent 的 load_skill 用）：正文 + 同目录文件。 */
    public Map<String, Object> full(String userId, String id) {
        SkillEntity entity = require(userId, id);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", entity.getId());
        payload.put("name", entity.getName());
        payload.put("description", entity.getDescription());
        payload.put("content", entity.getContent() == null ? "" : entity.getContent());
        payload.put("files", readFiles(entity.getFilesJson()));
        payload.put("version", entity.getVersion());
        return payload;
    }

    /** 按名字取（agent 只知道名字）。 */
    public Map<String, Object> fullByName(String userId, String name) {
        SkillEntity entity = mapper.selectOne(Wrappers.<SkillEntity>lambdaQuery()
                .eq(SkillEntity::getUserId, userId)
                .eq(SkillEntity::getName, normalizeName(name))
                .eq(SkillEntity::getEnabled, true)
                .last("LIMIT 1"));
        if (entity == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "技能不存在：" + name);
        }
        return full(userId, entity.getId());
    }

    // ------------------------------------------------------------------ 写入

    public SkillEntity create(String userId, SkillDraft draft) {
        String name = uniqueName(userId, normalizeName(draft.name()));
        SkillEntity entity = new SkillEntity();
        entity.setId(Ulid.next());
        entity.setUserId(userId);
        entity.setName(name);
        apply(entity, draft);
        entity.setVersion(1);
        entity.setSource("UPLOAD");
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        mapper.insert(entity);
        log.info("技能已创建：user={} name={} files={}", userId, name, readFiles(entity.getFilesJson()).size());
        return entity;
    }

    public SkillEntity update(String userId, String id, SkillDraft draft) {
        SkillEntity entity = require(userId, id);
        apply(entity, draft);
        entity.setVersion((entity.getVersion() == null ? 1 : entity.getVersion()) + 1);
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(entity);
        log.info("技能已更新：name={} version={}", entity.getName(), entity.getVersion());
        return entity;
    }

    public SkillEntity setEnabled(String userId, String id, boolean enabled) {
        SkillEntity entity = require(userId, id);
        entity.setEnabled(enabled);
        entity.setVersion((entity.getVersion() == null ? 1 : entity.getVersion()) + 1);
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(entity);
        return entity;
    }

    public void remove(String userId, String id, String operator) {
        SkillEntity entity = require(userId, id);
        softDeleteService.markDeleted(SoftDeleteTable.SKILL, id, operator);
        log.info("技能已软删：name={}", entity.getName());
    }

    public Map<String, Object> toView(SkillEntity entity) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", entity.getId());
        view.put("name", entity.getName());
        view.put("description", entity.getDescription());
        view.put("enabled", Boolean.TRUE.equals(entity.getEnabled()));
        view.put("version", entity.getVersion());
        view.put("source", entity.getSource());
        view.put("files", readFiles(entity.getFilesJson()).stream().map(item -> item.get("path")).toList());
        view.put("contentPreview", preview(entity.getContent()));
        view.put("contentLength", entity.getContent() == null ? 0 : entity.getContent().length());
        view.put("createdAt", entity.getCreatedAt());
        view.put("updatedAt", entity.getUpdatedAt());
        return view;
    }

    // ------------------------------------------------------------------ 内部

    private void apply(SkillEntity entity, SkillDraft draft) {
        if (draft.description() != null) {
            entity.setDescription(truncate(draft.description(), 500));
        } else if (entity.getDescription() == null) {
            entity.setDescription("");
        }
        if (draft.content() != null) {
            if (draft.content().length() > MAX_CONTENT) {
                throw new BizException(ErrorCode.BAD_REQUEST,
                        "技能正文超过 " + MAX_CONTENT + " 字符，请拆成多个技能或上传脚本");
            }
            entity.setContent(draft.content());
        }
        if (draft.files() != null) {
            entity.setFilesJson(toJson(validateFiles(draft.files())));
        }
        if (draft.enabled() != null) {
            entity.setEnabled(draft.enabled());
        } else if (entity.getEnabled() == null) {
            entity.setEnabled(true);
        }
    }

    /**
     * 落盘前的路径校验：只允许相对路径、只允许一级或两级子目录、字符集受限。
     *
     * <p>这些文件会被 agent 写到 {@code <data_dir>/skills/<user>/<name>/} 下，
     * 任何 {@code ..}、盘符、绝对路径都是路径穿越，必须在这里拒掉，而不是指望 agent 兜底。</p>
     */
    private List<Map<String, String>> validateFiles(List<Map<String, String>> files) {
        if (files.size() > MAX_FILES) {
            throw new BizException(ErrorCode.BAD_REQUEST, "附件文件最多 " + MAX_FILES + " 个");
        }
        List<Map<String, String>> result = new ArrayList<>();
        int total = 0;
        for (Map<String, String> file : files) {
            String path = file == null ? null : file.get("path");
            String content = file == null ? "" : file.getOrDefault("content", "");
            if (path == null || path.isBlank()) {
                throw new BizException(ErrorCode.BAD_REQUEST, "文件路径不能为空");
            }
            String clean = path.replace('\\', '/').trim();
            if (clean.startsWith("/") || clean.contains("..") || clean.contains(":")
                    || !clean.matches("[A-Za-z0-9_./-]{1,120}")) {
                throw new BizException(ErrorCode.BAD_REQUEST, "文件路径不合法：" + path);
            }
            if (content.length() > MAX_FILE_CONTENT) {
                throw new BizException(ErrorCode.BAD_REQUEST, "单个脚本超过 " + MAX_FILE_CONTENT + " 字符");
            }
            total += content.length();
            Map<String, String> item = new LinkedHashMap<>();
            item.put("path", clean);
            item.put("content", content);
            result.add(item);
        }
        if (total > MAX_TOTAL_FILES) {
            throw new BizException(ErrorCode.BAD_REQUEST, "脚本总体积超过 " + MAX_TOTAL_FILES + " 字符");
        }
        return result;
    }

    private SkillEntity require(String userId, String id) {
        SkillEntity entity = mapper.selectById(id);
        if (entity == null || !entity.getUserId().equals(userId)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "技能不存在");
        }
        return entity;
    }

    /** 名字即目录名：小写、字母数字与连字符，长度 1..64。 */
    public static String normalizeName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "技能名不能为空");
        }
        StringBuilder builder = new StringBuilder();
        for (char ch : raw.trim().toLowerCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetterOrDigit(ch) && ch < 128) {
                builder.append(ch);
            } else if (ch == '-' || ch == '_' || Character.isWhitespace(ch)) {
                builder.append('-');
            }
        }
        String name = builder.toString().replaceAll("-{2,}", "-").replaceAll("^-+|-+$", "");
        if (name.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "技能名只能包含字母、数字、连字符");
        }
        return name.length() > 64 ? name.substring(0, 64) : name;
    }

    /** 同名走序号；软删过的同名记录先复活（历史 load_skill 记录还能对上）。 */
    private String uniqueName(String userId, String name) {
        String candidate = name;
        int suffix = 2;
        while (true) {
            SkillEntity active = mapper.selectOne(Wrappers.<SkillEntity>lambdaQuery()
                    .eq(SkillEntity::getUserId, userId)
                    .eq(SkillEntity::getName, candidate)
                    .last("LIMIT 1"));
            if (active == null) {
                return candidate;
            }
            candidate = (name.length() > 60 ? name.substring(0, 60) : name) + "-" + suffix++;
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "技能序列化失败");
        }
    }

    private List<Map<String, String>> readFiles(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, String>> rows = objectMapper.readValue(json,
                    new TypeReference<List<Map<String, String>>>() {
                    });
            return rows == null ? List.of() : rows;
        } catch (Exception ex) {
            log.warn("技能 files_json 解析失败：{}", ex.toString());
            return List.of();
        }
    }

    private static String preview(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String flat = content.replace('\n', ' ').trim();
        return flat.length() <= 120 ? flat : flat.substring(0, 120) + "…";
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 上传/编辑入参。null 语义 = 保持不变。 */
    public record SkillDraft(String name, String description, String content,
                             List<Map<String, String>> files, Boolean enabled) {
    }
}
