package com.aida.model.domain;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;

/**
 * 主密钥来源（SPEC §9.3 KMS-lite 的第一、二层）。
 *
 * <p>优先级：</p>
 * <ol>
 *   <li>{@code AIDA_MASTER_KEY}（环境变量/服务器部署）——支持 base64、64 位 hex 或任意口令（走 SHA-256 派生）；</li>
 *   <li>本地密钥文件（桌面版/开发）——不存在则生成 32 字节随机值并落盘，权限尽量收紧。</li>
 * </ol>
 *
 * <p>密钥**永不打印**；日志里只出现来源标记（env / file）。DPAPI 包裹属于 M5 发行版，
 * 这里先留 {@link #describeSource()} 作为后续接入点。</p>
 */
@Component
public class MasterKeyProvider {

    private static final Logger log = LoggerFactory.getLogger(MasterKeyProvider.class);

    private static final int KEY_BYTES = 32;
    private static final String ALGORITHM = "AES";

    private final SecretKey key;
    private final String source;

    public MasterKeyProvider(AidaProperties props) {
        String fromEnv = props.getSecurity().getMasterKey();
        if (fromEnv != null && !fromEnv.isBlank()) {
            this.key = new SecretKeySpec(derive(fromEnv), ALGORITHM);
            this.source = "env";
            log.info("模型密钥主密钥来源：环境变量");
            return;
        }
        Path file = masterKeyFile(props);
        this.key = new SecretKeySpec(loadOrCreate(file), ALGORITHM);
        this.source = "file:" + file;
        log.warn("模型密钥主密钥来源：本地文件 {}（服务器部署请改用 AIDA_MASTER_KEY）", file);
    }

    /** 主密钥文件：优先配置项，其次 {@code ${aida.data-dir}/master.key}。 */
    private static Path masterKeyFile(AidaProperties props) {
        String configured = props.getSecurity().getMasterKeyFile();
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        String dataDir = props.getDataDir();
        Path base = (dataDir == null || dataDir.isBlank())
                ? Path.of(System.getProperty("user.home"), ".aida")
                : Path.of(dataDir);
        return base.resolve("master.key");
    }

    public SecretKey key() {
        return key;
    }

    public String describeSource() {
        return source;
    }

    // ------------------------------------------------------------------ 内部

    private static byte[] derive(String raw) {
        byte[] asBytes = raw.getBytes(StandardCharsets.UTF_8);
        try {
            byte[] decoded = Base64.getDecoder().decode(raw);
            if (decoded.length == KEY_BYTES) {
                return decoded;
            }
        } catch (IllegalArgumentException ignored) {
            // 不是 base64，继续尝试 hex
        }
        if (raw.length() == KEY_BYTES * 2) {
            try {
                return HexFormat.of().parseHex(raw);
            } catch (IllegalArgumentException ignored) {
                // 不是 hex
            }
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(asBytes);
        } catch (Exception ex) {
            throw new IllegalStateException("无法初始化主密钥", ex);
        }
    }

    private static byte[] loadOrCreate(Path file) {
        try {
            if (Files.exists(file)) {
                String text = Files.readString(file, StandardCharsets.UTF_8).trim();
                byte[] decoded = HexFormat.of().parseHex(text);
                if (decoded.length != KEY_BYTES) {
                    throw new IllegalStateException("主密钥文件长度非法：" + file);
                }
                return decoded;
            }
            Files.createDirectories(file.getParent());
            byte[] generated = new byte[KEY_BYTES];
            new SecureRandom().nextBytes(generated);
            Files.writeString(file, HexFormat.of().formatHex(generated), StandardCharsets.UTF_8);
            restrictPermissions(file);
            log.warn("已生成新的本地主密钥 {}；请务必备份，丢失后已存的 API Key 无法解密", file);
            return generated;
        } catch (IOException ex) {
            throw new BizException(ErrorCode.CONFIG_INVALID, "无法读写主密钥文件：" + file);
        }
    }

    private static void restrictPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 不走 POSIX 权限；目录 ACL 由安装器负责（M5）
        }
    }
}
