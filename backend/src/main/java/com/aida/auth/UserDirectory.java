package com.aida.auth;

import com.aida.auth.store.SysUserEntity;
import com.aida.auth.store.SysUserMapper;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.rbac.PermissionService;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 账号目录：查询、开户、改角色、停用、以及**身份迁移**。
 *
 * <p>身份迁移这一段是本阶段最容易被忽略、但必须先做的事：M0–M5-2 期间
 * {@code chat_session.user_id} 等列存的是**用户名**（JWT 的 subject 就是它），
 * 而多用户阶段统一改成 {@code sys_user.id}（ULID）。不迁移的话，升级后
 * 老用户登录会看到"会话全没了"——数据还在，只是归属换了 key。</p>
 *
 * <p>迁移是幂等的：只在 {@code user_id = '<用户名>'} 的行存在时才动，改完这些行
 * 就再也不会被匹配（新值是 ULID）。它不删除任何行，也不改任何业务字段。</p>
 */
@Service
public class UserDirectory {

    private static final Logger log = LoggerFactory.getLogger(UserDirectory.class);

    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9._-]{3,64}$");
    private static final Set<String> ROLES = Set.of("ADMIN", "USER");

    /**
     * 曾经存用户名、现在必须存 userId 的表。顺序无所谓，单独捕获异常：
     * 某个版本没有某张表时，不该让整个启动失败。
     */
    private static final String[] LEGACY_OWNED_TABLES = {
            "chat_session", "agent_run", "audit_log", "bg_task", "scheduled_task",
            "agent_memory", "file_object", "kb_document", "kb_chunk", "kb_citation",
            "channel_account", "channel_message", "channel_otp", "mcp_server", "skill"
    };

    private final SysUserMapper mapper;
    private final PasswordEncoder passwordEncoder;
    private final SoftDeleteService softDeleteService;
    private final JdbcTemplate jdbc;
    private final PermissionService permissions;
    /** 每次请求都要判角色的"当前值"；缓存 10 秒，改角色/停用时主动失效。 */
    private final Map<String, CachedRole> roleCache = new ConcurrentHashMap<>();

    private static final long ROLE_TTL_MS = 10_000L;

    private record CachedRole(String role, String status, long loadedAt) {
    }

    public UserDirectory(SysUserMapper mapper, PasswordEncoder passwordEncoder,
                         SoftDeleteService softDeleteService, JdbcTemplate jdbc,
                         PermissionService permissions) {
        this.mapper = mapper;
        this.passwordEncoder = passwordEncoder;
        this.softDeleteService = softDeleteService;
        this.jdbc = jdbc;
        this.permissions = permissions;
    }

    // ------------------------------------------------------------------ 身份判定

    /**
     * 当前登录者的**实时**角色：ACTIVE 才返回，否则 empty。
     *
     * <p>为什么不直接用令牌里的 {@code role} 声明：令牌 15 分钟有效，把角色写进令牌
     * 等于"降级要等 15 分钟才生效"。这里每次请求回一次库（10 秒缓存），
     * 改角色、停用账号都能在秒级生效——这才是多用户系统该有的行为。</p>
     */
    public Optional<String> activeRole(String userId) {
        if (!StringUtils.hasText(userId)) {
            return Optional.empty();
        }
        long now = System.currentTimeMillis();
        CachedRole cached = roleCache.get(userId);
        if (cached != null && now - cached.loadedAt() < ROLE_TTL_MS) {
            return "ACTIVE".equals(cached.status()) ? Optional.of(cached.role()) : Optional.empty();
        }
        SysUserEntity user = mapper.selectById(userId);
        if (user == null) {
            roleCache.remove(userId);
            return Optional.empty();
        }
        roleCache.put(userId, new CachedRole(user.getRole(), user.getStatus(), now));
        return "ACTIVE".equals(user.getStatus()) ? Optional.of(user.getRole()) : Optional.empty();
    }

    public void invalidateRole(String userId) {
        if (userId != null) {
            roleCache.remove(userId);
        }
    }

    // ------------------------------------------------------------------ 查询

    public Optional<SysUserEntity> findById(String id) {
        if (!StringUtils.hasText(id)) {
            return Optional.empty();
        }
        return Optional.ofNullable(mapper.selectById(id));
    }

    public SysUserEntity requireById(String id) {
        return findById(id).orElseThrow(() -> new BizException(ErrorCode.UNAUTHORIZED));
    }

    /** 按用户名查（含 DISABLED，调用方自己判状态：登录失败与"已停用"要给同一句话）。 */
    public Optional<SysUserEntity> findByUsername(String username) {
        if (!StringUtils.hasText(username)) {
            return Optional.empty();
        }
        List<SysUserEntity> rows = mapper.selectList(Wrappers.<SysUserEntity>lambdaQuery()
                .eq(SysUserEntity::getUsername, username.trim())
                .last("LIMIT 1"));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<SysUserEntity> list(int limit) {
        return mapper.selectList(Wrappers.<SysUserEntity>lambdaQuery()
                .orderByAsc(SysUserEntity::getCreatedAt)
                .last("LIMIT " + Math.max(1, Math.min(limit, 200))));
    }

    public long countActiveAdmins() {
        return mapper.selectCount(Wrappers.<SysUserEntity>lambdaQuery()
                .eq(SysUserEntity::getRole, "ADMIN")
                .eq(SysUserEntity::getStatus, "ACTIVE"));
    }

    // ------------------------------------------------------------------ 写入

    @Transactional
    public SysUserEntity create(String username, String rawPassword, String displayName, String role) {
        String name = normalizeUsername(username);
        if (findByUsername(name).isPresent()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "用户名已存在");
        }
        String password = requirePassword(rawPassword);
        String hash = passwordEncoder.encode(password);
        // 软删过的同名账号：复活原行，而不是 INSERT。
        // uk_sys_user_username 是唯一索引，软删行同样占着这个值——
        // 直接插会撞唯一键（500），而"复活"顺带保住历史审计的 user_id 连续性。
        Optional<SysUserEntity> revived = reviveDeleted(name, hash,
                StringUtils.hasText(displayName) ? displayName.trim() : name, normalizeRole(role));
        if (revived.isPresent()) {
            log.info("账号已复活：username={} id={}", name, revived.get().getId());
            return revived.get();
        }
        LocalDateTime now = now();
        SysUserEntity entity = new SysUserEntity();
        entity.setId(Ulid.next());
        entity.setUsername(name);
        entity.setPasswordHash(hash);
        entity.setDisplayName(StringUtils.hasText(displayName) ? displayName.trim() : name);
        entity.setRole(normalizeRole(role));
        entity.setStatus("ACTIVE");
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        mapper.insert(entity);
        log.info("账号已创建：username={} role={}", name, entity.getRole());
        return entity;
    }

    /**
     * 把软删的同名行恢复成可用账号（不存在则返回 empty）。
     *
     * <p>{@code @TableLogic} 会把 del_status=1 的行从所有 select 里过滤掉，
     * 所以这里只能用裸 SQL 判断"是否真的有一条被删的旧行"。</p>
     */
    private Optional<SysUserEntity> reviveDeleted(String username, String passwordHash,
                                                  String displayName, String role) {
        List<String> ids = jdbc.queryForList(
                "SELECT id FROM sys_user WHERE username = ? AND del_status = 1 LIMIT 1",
                String.class, username);
        if (ids.isEmpty()) {
            return Optional.empty();
        }
        String id = ids.get(0);
        jdbc.update("UPDATE sys_user SET del_status = 0, del_by = NULL, password_hash = ?, "
                        + "display_name = ?, role = ?, status = 'ACTIVE', updated_at = ? WHERE id = ?",
                passwordHash, displayName, role, now(), id);
        return findById(id);
    }

    /**
     * 改显示名 / 角色 / 状态。三道自锁保护：
     * 不能把自己停用、不能把自己降级、不能把最后一个 ADMIN 降级或停用——
     * 这三种情况都会让系统"再也没有人能改配置"，只能进数据库手改。
     */
    @Transactional
    public SysUserEntity update(String id, String operatorId, String displayName, String role, String status) {
        SysUserEntity current = requireById(id);
        boolean self = id.equals(operatorId);
        String nextRole = StringUtils.hasText(role) ? normalizeRole(role) : current.getRole();
        String nextStatus = StringUtils.hasText(status) ? normalizeStatus(status) : current.getStatus();
        boolean losingAdmin = "ADMIN".equals(current.getRole())
                && (!"ADMIN".equals(nextRole) || !"ACTIVE".equals(nextStatus));
        if (losingAdmin && countActiveAdmins() <= 1) {
            throw new BizException(ErrorCode.BAD_REQUEST, "这是最后一个管理员，不能降级或停用");
        }
        if (self && !"ACTIVE".equals(nextStatus)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不能停用当前登录的账号");
        }
        if (self && !current.getRole().equals(nextRole)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不能修改自己的角色");
        }
        SysUserEntity update = new SysUserEntity();
        update.setId(id);
        update.setDisplayName(StringUtils.hasText(displayName) ? displayName.trim() : current.getDisplayName());
        update.setRole(nextRole);
        update.setStatus(nextStatus);
        update.setUpdatedAt(now());
        mapper.updateById(update);
        // 角色/状态变了要让两个缓存都立刻失效：否则"改完要等一会儿"会被当成 bug 报上来
        invalidateRole(id);
        permissions.invalidate();
        log.info("账号已更新：id={} role={} status={} by={}", id, nextRole, nextStatus, operatorId);
        return requireById(id);
    }

    @Transactional
    public void resetPassword(String id, String rawPassword) {
        String password = requirePassword(rawPassword);
        SysUserEntity update = new SysUserEntity();
        update.setId(id);
        update.setPasswordHash(passwordEncoder.encode(password));
        update.setUpdatedAt(now());
        mapper.updateById(update);
        log.info("密码已重置：id={}", id);
    }

    @Transactional
    public void remove(String id, String operatorId) {
        SysUserEntity current = requireById(id);
        if (id.equals(operatorId)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不能删除当前登录的账号");
        }
        if ("ADMIN".equals(current.getRole()) && countActiveAdmins() <= 1) {
            throw new BizException(ErrorCode.BAD_REQUEST, "这是最后一个管理员，不能删除");
        }
        softDeleteService.markDeleted(SoftDeleteTable.SYS_USER, id, operatorId);
        invalidateRole(id);
        log.info("账号已软删：id={} username={} by={}", id, current.getUsername(), operatorId);
    }

    public void touchLogin(String id) {
        SysUserEntity update = new SysUserEntity();
        update.setId(id);
        update.setLastLoginAt(now());
        update.setUpdatedAt(now());
        mapper.updateById(update);
    }

    // ------------------------------------------------------------------ 启动引导

    /**
     * 确保配置里的管理员存在，并把历史行上的"用户名 user_id"改写成它的 ULID。
     *
     * <p>只在启动时调用。DB 模式且库里已有账号时不动任何行——多用户环境不能让
     * 一次重启把配置里的账号又插一遍。</p>
     */
    @Transactional
    public SysUserEntity bootstrapAdmin(String username, String passwordHash, String displayName, String role) {
        String name = normalizeUsername(username);
        Optional<SysUserEntity> existing = findByUsername(name);
        SysUserEntity admin = existing.orElseGet(() -> {
            // 与 create 同样的道理：软删过的同名行要复活，不能 INSERT
            Optional<SysUserEntity> revived = reviveDeleted(name, passwordHash,
                    StringUtils.hasText(displayName) ? displayName : name, normalizeRole(role));
            if (revived.isPresent()) {
                log.info("已按配置复活管理员账号：username={} id={}", name, revived.get().getId());
                return revived.get();
            }
            SysUserEntity entity = new SysUserEntity();
            entity.setId(Ulid.next());
            entity.setUsername(name);
            entity.setPasswordHash(passwordHash);
            entity.setDisplayName(StringUtils.hasText(displayName) ? displayName : name);
            entity.setRole(normalizeRole(role));
            entity.setStatus("ACTIVE");
            entity.setCreatedAt(now());
            entity.setUpdatedAt(now());
            mapper.insert(entity);
            log.info("已按配置创建管理员账号：username={} id={}", name, entity.getId());
            return entity;
        });
        migrateLegacyOwnership(name, admin.getId());
        return admin;
    }

    /** 把 {@code user_id = 用户名} 的历史行改指向 ULID；返回总影响行数（0 表示无事可做）。 */
    public int migrateLegacyOwnership(String username, String userId) {
        if (!StringUtils.hasText(username) || !StringUtils.hasText(userId) || username.equals(userId)) {
            return 0;
        }
        int total = 0;
        for (String table : LEGACY_OWNED_TABLES) {
            try {
                int affected = jdbc.update("UPDATE " + table + " SET user_id = ? WHERE user_id = ?",
                        userId, username);
                if (affected > 0) {
                    log.info("身份迁移：{}.user_id {} -> {}（{} 行）", table, username, userId, affected);
                    total += affected;
                }
            } catch (RuntimeException ex) {
                log.warn("身份迁移跳过 {}：{}", table, ex.toString());
            }
        }
        if (total > 0) {
            log.info("身份迁移完成：username={} -> userId={}，共 {} 行", username, userId, total);
        }
        return total;
    }

    // ------------------------------------------------------------------ 校验

    private String normalizeUsername(String username) {
        String name = username == null ? "" : username.trim();
        if (!USERNAME.matcher(name).matches()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "用户名需为 3–64 位字母、数字、点、下划线或短横线");
        }
        return name;
    }

    private String requirePassword(String raw) {
        if (raw == null || raw.length() < 8 || raw.length() > 64) {
            throw new BizException(ErrorCode.BAD_REQUEST, "密码长度需为 8–64 位");
        }
        return raw;
    }

    private String normalizeRole(String role) {
        String value = role == null ? "USER" : role.trim().toUpperCase(Locale.ROOT);
        if (!ROLES.contains(value)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "角色只能是 ADMIN 或 USER");
        }
        return value;
    }

    private String normalizeStatus(String status) {
        String value = status == null ? "ACTIVE" : status.trim().toUpperCase(Locale.ROOT);
        if (!"ACTIVE".equals(value) && !"DISABLED".equals(value)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "状态只能是 ACTIVE 或 DISABLED");
        }
        return value;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
