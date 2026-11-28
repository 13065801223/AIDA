package com.aida.channel.service;

import com.aida.channel.store.ChannelAccountEntity;
import com.aida.channel.store.ChannelAccountMapper;
import com.aida.common.Ulid;
import com.aida.permission.domain.PermissionMode;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/**
 * 远程入口白名单与审批 PIN。
 *
 * <p>白名单是**唯一**的入站判据：不在表里的 peer 一律丢弃，不建会话、不跑工具。
 * PIN 只存 BCrypt 摘要，任何接口都不返回明文。</p>
 */
@Service
public class ChannelAccountService {

    private static final Logger log = LoggerFactory.getLogger(ChannelAccountService.class);

    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(10);

    private final ChannelAccountMapper mapper;
    private final JdbcTemplate jdbc;

    public ChannelAccountService(ChannelAccountMapper mapper, JdbcTemplate jdbc) {
        this.mapper = mapper;
        this.jdbc = jdbc;
    }

    /** 命中白名单且启用；未命中返回 empty（调用方必须丢弃）。 */
    public Optional<ChannelAccountEntity> findAllowed(String channel, String externalId) {
        if (channel == null || externalId == null || externalId.isBlank()) {
            return Optional.empty();
        }
        ChannelAccountEntity row = mapper.selectOne(Wrappers.<ChannelAccountEntity>lambdaQuery()
                .eq(ChannelAccountEntity::getChannel, channel)
                .eq(ChannelAccountEntity::getExternalId, externalId)
                .eq(ChannelAccountEntity::getEnabled, true)
                .last("LIMIT 1"));
        return Optional.ofNullable(row);
    }

    public List<ChannelAccountEntity> list(String userId) {
        return mapper.selectList(Wrappers.<ChannelAccountEntity>lambdaQuery()
                .eq(userId != null && !userId.isBlank(), ChannelAccountEntity::getUserId, userId)
                .orderByDesc(ChannelAccountEntity::getCreatedAt));
    }

    /**
     * 登记白名单（前端/初始化脚本用）。
     *
     * <p>为什么不用 {@code findAny}+insert 就完事：{@code del_status} 上有 {@code @TableLogic}，
     * 普通查询会自动带 {@code del_status=0}，看不到软删的那条；而唯一索引
     * {@code uk_channel_account_external(channel, external_id)} 不含 del_status，
     * 于是"删掉再加回来"必然 INSERT 撞索引 → 500。这里显式包含软删记录，命中就复活。</p>
     */
    public ChannelAccountEntity register(String userId, String channel, String externalId, String displayName) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<String> ids = jdbc.queryForList(
                "SELECT id FROM channel_account WHERE channel = ? AND external_id = ? LIMIT 1",
                String.class, channel, externalId);
        if (!ids.isEmpty()) {
            String id = ids.get(0);
            jdbc.update("UPDATE channel_account SET del_status = 0, del_by = NULL, enabled = 1, "
                            + "display_name = COALESCE(?, display_name), updated_at = ? WHERE id = ?",
                    displayName, Timestamp.valueOf(now), id);
            ChannelAccountEntity row = mapper.selectById(id);
            log.info("白名单已登记（复活已有记录）：channel={} externalId={}", channel, mask(externalId));
            return row;
        }
        ChannelAccountEntity entity = new ChannelAccountEntity();
        entity.setId(Ulid.next());
        entity.setUserId(userId);
        entity.setChannel(channel);
        entity.setExternalId(externalId);
        entity.setDisplayName(displayName == null ? "" : displayName);
        entity.setEnabled(true);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        mapper.insert(entity);
        log.info("白名单已登记：channel={} externalId={}", channel, mask(externalId));
        return entity;
    }

    /** 软删白名单（解除某个人对这台电脑的指挥权）。 */
    public void remove(String id, String userId) {
        ChannelAccountEntity row = mapper.selectById(id);
        if (row == null) {
            throw new IllegalArgumentException("白名单记录不存在");
        }
        jdbc.update("UPDATE channel_account SET del_status = 1, del_by = ?, enabled = 0, "
                + "updated_at = ? WHERE id = ?", userId, Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC)), id);
        log.info("白名单已软删：channel={} externalId={}", row.getChannel(), mask(row.getExternalId()));
    }

    /** 设置/重置审批 PIN（6 位数字）。 */
    public void setPin(String id, String pin) {
        if (pin == null || !pin.matches("\\d{6}")) {
            throw new IllegalArgumentException("PIN 必须是 6 位数字");
        }
        ChannelAccountEntity row = mapper.selectById(id);
        if (row == null) {
            throw new IllegalArgumentException("白名单记录不存在");
        }
        row.setPinHash(ENCODER.encode(pin));
        row.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(row);
    }

    public boolean hasPin(ChannelAccountEntity account) {
        return account != null && account.getPinHash() != null && !account.getPinHash().isBlank();
    }

    // ------------------------------------------------------------------ 渠道权限策略

    /** 每次 CONFIRM 都要一次性口令（默认，与 M4 行为一致）。 */
    public static final String MODE_STRICT = PermissionMode.STRICT.name();
    /** 自动批准 CONFIRM 并写审计：给"自己手机上的通道"用，免得每条指令都要口令。 */
    public static final String MODE_TRUSTED = PermissionMode.TRUSTED.name();
    /** 拒绝一切 CONFIRM：只允许读类操作，适合临时把电脑借给别人看。 */
    public static final String MODE_READONLY = PermissionMode.READONLY.name();

    /**
     * 非法值一律退回 STRICT：安全策略出错时必须往严的方向退。
     *
     * <p>三档的定义与 Web 会话共用 {@link PermissionMode}，两边只有一处实现——
     * 否则"远程免审批 / 本机只读"迟早会演进成两套语义。</p>
     */
    public static String normalizeMode(String raw) {
        return PermissionMode.parse(raw).name();
    }

    public String modeOf(ChannelAccountEntity account) {
        return account == null ? MODE_STRICT : normalizeMode(account.getPermissionMode());
    }

    /** 改通道的审批策略。DENY 级工具不受影响（它们不走审批，直接硬拒）。 */
    public ChannelAccountEntity setPermissionMode(String id, String mode) {
        ChannelAccountEntity row = mapper.selectById(id);
        if (row == null) {
            throw new IllegalArgumentException("白名单记录不存在");
        }
        String normalized = normalizeMode(mode);
        row.setPermissionMode(normalized);
        row.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(row);
        log.info("渠道权限已更新：channel={} externalId={} mode={}",
                row.getChannel(), mask(row.getExternalId()), normalized);
        return row;
    }

    /** 校验 PIN。空摘要视为未设置，直接 false。 */
    public boolean verifyPin(ChannelAccountEntity account, String pin) {
        if (!hasPin(account) || pin == null) {
            return false;
        }
        return ENCODER.matches(pin, account.getPinHash());
    }

    private Optional<ChannelAccountEntity> findAny(String channel, String externalId) {
        ChannelAccountEntity row = mapper.selectOne(Wrappers.<ChannelAccountEntity>lambdaQuery()
                .eq(ChannelAccountEntity::getChannel, channel)
                .eq(ChannelAccountEntity::getExternalId, externalId)
                .last("LIMIT 1"));
        return Optional.ofNullable(row);
    }

    private static String mask(String value) {
        if (value == null || value.length() <= 6) {
            return "***";
        }
        return value.substring(0, 3) + "***" + value.substring(value.length() - 3);
    }
}
