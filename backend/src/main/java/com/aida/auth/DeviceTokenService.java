package com.aida.auth;

import com.aida.auth.store.AuthDeviceEntity;
import com.aida.auth.store.AuthDeviceMapper;
import com.aida.auth.store.SysUserEntity;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.config.AidaProperties;
import com.aida.license.HardwareFingerprint;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;

/**
 * "记住此设备"（M5-7）。
 *
 * <p>语义：用户**显式输过一次密码**并勾选记住后，签发一枚本机凭据；之后启动时
 * 凭据 + 硬件指纹换 JWT。它等价于浏览器的 persistent cookie，但多了指纹绑定，
 * 把文件拷到另一台机器上不能登录。</p>
 *
 * <p>落盘位置与桌面壳约定：{@code {data-dir}/desktop/device.token}（明文，一行）。
 * 库里只有 SHA-256，泄库不等于可登录。</p>
 */
@Service
public class DeviceTokenService {

    private static final Logger log = LoggerFactory.getLogger(DeviceTokenService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AidaProperties props;
    private final AuthDeviceMapper mapper;
    private final UserDirectory users;

    public DeviceTokenService(AidaProperties props, AuthDeviceMapper mapper, UserDirectory users) {
        this.props = props;
        this.mapper = mapper;
        this.users = users;
    }

    public boolean enabled() {
        return props.getAuth().getRemember().isEnabled();
    }

    public Path tokenFile() {
        return Path.of(props.getDataDir(), "desktop", "device.token");
    }

    /** 登录成功且勾选"记住"时调用：签发并落盘。 */
    public void remember(SysUserEntity user, String ua) {
        if (!enabled()) {
            return;
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        LocalDateTime now = LocalDateTime.now();
        AuthDeviceEntity entity = new AuthDeviceEntity();
        entity.setId(Ulid.next());
        entity.setUserId(user.getId());
        entity.setTokenHash(sha256(token));
        entity.setFingerprint(HardwareFingerprint.current());
        entity.setExpiresAt(now.plusDays(props.getAuth().getRemember().getTtlDays()));
        entity.setRevoked(false);
        entity.setUa(truncate(ua));
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDelStatus(0);
        entity.setDelBy("");
        mapper.insert(entity);
        writeToken(token);
        log.info("已签发本机免登录凭据：user={} 有效期={}天", user.getUsername(),
                props.getAuth().getRemember().getTtlDays());
    }

    /**
     * 用本机凭据换身份。
     *
     * @return 空 = 没有凭据/已过期/指纹不符/账号被停用；调用方回登录页，不报 500
     */
    public Optional<SysUserEntity> login(String ua) {
        if (!enabled()) {
            return Optional.empty();
        }
        String token = readToken();
        if (token.isEmpty()) {
            return Optional.empty();
        }
        AuthDeviceEntity device = mapper.selectOne(Wrappers.<AuthDeviceEntity>lambdaQuery()
                .eq(AuthDeviceEntity::getTokenHash, sha256(token))
                .eq(AuthDeviceEntity::getRevoked, false)
                .last("LIMIT 1"));
        if (device == null) {
            return Optional.empty();
        }
        if (device.getExpiresAt() == null || device.getExpiresAt().isBefore(LocalDateTime.now())) {
            log.info("本机凭据已过期：user={}", device.getUserId());
            return Optional.empty();
        }
        // 指纹不符：拷贝到别的机器了，直接判失效（不删库，留审计）
        if (!HardwareFingerprint.current().equals(device.getFingerprint())) {
            log.warn("本机凭据指纹不符（疑似换机）：user={}", device.getUserId());
            return Optional.empty();
        }
        SysUserEntity user = users.findById(device.getUserId()).orElse(null);
        if (user == null || !"ACTIVE".equals(user.getStatus())) {
            return Optional.empty();
        }
        device.setLastUsedAt(LocalDateTime.now());
        device.setUpdatedAt(LocalDateTime.now());
        device.setUa(truncate(ua));
        mapper.updateById(device);
        return Optional.of(user);
    }

    /** 退出登录：吊销当前凭据并删除文件。没有凭据时是空操作。 */
    public void revokeCurrent(String userId) {
        String token = readToken();
        if (!token.isEmpty()) {
            AuthDeviceEntity device = mapper.selectOne(Wrappers.<AuthDeviceEntity>lambdaQuery()
                    .eq(AuthDeviceEntity::getTokenHash, sha256(token))
                    .last("LIMIT 1"));
            if (device != null && (userId == null || device.getUserId().equals(userId))) {
                device.setRevoked(true);
                device.setUpdatedAt(LocalDateTime.now());
                mapper.updateById(device);
            }
        }
        deleteToken();
    }

    /** 改密/停用/删除账号：把该用户所有设备的凭据一并吊销。 */
    public void revokeAll(String userId) {
        if (!enabled() || userId == null) {
            return;
        }
        try {
            AuthDeviceEntity update = new AuthDeviceEntity();
            update.setRevoked(true);
            update.setUpdatedAt(LocalDateTime.now());
            mapper.update(update, Wrappers.<AuthDeviceEntity>lambdaUpdate()
                    .eq(AuthDeviceEntity::getUserId, userId)
                    .eq(AuthDeviceEntity::getRevoked, false));
        } catch (Exception ex) {
            log.warn("吊销用户本机凭据失败：user={} err={}", userId, ex.toString());
        }
        revokeCurrent(userId);
    }

    public void requireEnabled() {
        if (!enabled()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "当前环境未启用记住设备");
        }
    }

    // ------------------------------------------------------------------ 文件

    private void writeToken(String token) {
        try {
            Path file = tokenFile();
            Files.createDirectories(file.getParent());
            Files.writeString(file, token, StandardCharsets.US_ASCII);
            restrict(file);
        } catch (Exception ex) {
            // 写不了盘不该让登录失败：本次仍可用，只是下次要重新输密码
            log.warn("写入本机凭据失败（下次需重新登录）：{}", ex.toString());
        }
    }

    private String readToken() {
        try {
            Path file = tokenFile();
            return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.US_ASCII).trim() : "";
        } catch (Exception ex) {
            log.warn("读取本机凭据失败：{}", ex.toString());
            return "";
        }
    }

    private void deleteToken() {
        try {
            Files.deleteIfExists(tokenFile());
        } catch (Exception ex) {
            log.warn("删除本机凭据失败：{}", ex.toString());
        }
    }

    /** POSIX 上收敛到 600；Windows 走用户目录 ACL，不支持就跳过。 */
    private static void restrict(Path file) {
        try {
            Set<PosixFilePermission> permissions = Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(file, permissions);
        } catch (Exception ignored) {
            // Windows：文件在 %LOCALAPPDATA% 下，默认只有当前用户与管理员可读
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 255 ? value : value.substring(0, 255);
    }
}
