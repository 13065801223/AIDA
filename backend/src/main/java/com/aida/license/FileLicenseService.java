package com.aida.license;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * 文件式授权（M5-P6，默认关闭）。
 *
 * <p>授权码格式：{@code AIDA1.<payloadBase64Url>.<signatureBase64Url>}，
 * 签名算法 Ed25519，签的是 payload 的 Base64Url 文本（不做 JSON 规范化，
 * 避免"签发端与校验端序列化不同"导致验签失败）。payload 形如：</p>
 *
 * <pre>
 * {"v":1,"fingerprint":"A1B2...","licensee":"某某公司",
 *  "issuedAt":"2026-12-01T00:00:00Z","expiresAt":"2027-12-01T00:00:00Z",
 *  "features":["pro"]}
 * </pre>
 *
 * <p>三种失效：签名/格式不对（INVALID）、指纹不符（FINGERPRINT_MISMATCH）、
 * 过期（EXPIRED）。三种都进入只读降级，而不是直接拒绝启动——用户至少还能
 * 打开自己的数据、导出内容。</p>
 */
@Service
@ConditionalOnProperty(prefix = "aida.license", name = "enabled", havingValue = "true")
public class FileLicenseService implements LicenseService {

    private static final Logger log = LoggerFactory.getLogger(FileLicenseService.class);

    private static final String PREFIX = "AIDA1.";
    /** Ed25519 公钥的 X.509 SubjectPublicKeyInfo 前缀（RFC 8410），后接 32 字节裸公钥。 */
    private static final byte[] ED25519_SPKI_PREFIX = HexFormat.of()
            .parseHex("302a300506032b6570032100");

    private final AidaProperties props;
    private final ObjectMapper objectMapper;

    private volatile LicenseStatus status;

    public FileLicenseService(AidaProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        if (!StringUtils.hasText(props.getLicense().getPublicKey())) {
            throw new IllegalStateException("aida.license.enabled=true 但未配置 public-key（AIDA_LICENSE_PUBLIC_KEY）");
        }
    }

    @PostConstruct
    void load() {
        this.status = evaluate(readLicenseFile());
        log.info("授权状态：licensed={} readOnly={} reason={} fingerprint={}",
                status.licensed(), status.readOnly(), status.reason(), status.fingerprint());
    }

    @Override
    public LicenseStatus status() {
        return status;
    }

    @Override
    public LicenseStatus activate(String licenseText) {
        LicenseStatus evaluated = evaluate(licenseText);
        if (!evaluated.licensed()) {
            throw switch (evaluated.reason()) {
                case "EXPIRED" -> new BizException(ErrorCode.LICENSE_EXPIRED);
                case "FINGERPRINT_MISMATCH" -> new BizException(ErrorCode.LICENSE_FINGERPRINT_MISMATCH);
                default -> new BizException(ErrorCode.LICENSE_INVALID);
            };
        }
        writeLicenseFile(licenseText.trim());
        this.status = evaluated;
        log.info("授权激活成功：licensee={} expiresAt={}", evaluated.licensee(), evaluated.expiresAt());
        return evaluated;
    }

    @Override
    public LicenseStatus deactivate() {
        try {
            Files.deleteIfExists(licenseFile());
        } catch (Exception ex) {
            log.warn("删除授权文件失败：{}", ex.toString());
        }
        this.status = evaluate(null);
        return this.status;
    }

    @Override
    public boolean readOnly() {
        return status.readOnly();
    }

    // ------------------------------------------------------------------ 校验

    private LicenseStatus evaluate(String licenseText) {
        String fingerprint = HardwareFingerprint.current();
        boolean enforced = props.getLicense().isEnforced();
        if (!StringUtils.hasText(licenseText)) {
            return new LicenseStatus(true, false, enforced, fingerprint, "", "", List.of(), "NO_LICENSE");
        }
        String text = licenseText.trim();
        if (!text.startsWith(PREFIX)) {
            return invalid(fingerprint, "INVALID");
        }
        String[] parts = text.substring(PREFIX.length()).split("\\.");
        if (parts.length != 2) {
            return invalid(fingerprint, "INVALID");
        }
        try {
            byte[] signedBytes = parts[0].getBytes(StandardCharsets.US_ASCII);
            byte[] signature = Base64.getUrlDecoder().decode(parts[1]);
            if (!verify(signedBytes, signature)) {
                return invalid(fingerprint, "INVALID");
            }
            JsonNode payload = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[0]));
            String boundFingerprint = payload.path("fingerprint").asText("");
            String licensee = payload.path("licensee").asText("");
            String expiresAt = payload.path("expiresAt").asText("");
            List<String> features = new ArrayList<>();
            payload.path("features").forEach(node -> features.add(node.asText()));

            if (!"*".equals(boundFingerprint) && !boundFingerprint.equalsIgnoreCase(fingerprint)) {
                return new LicenseStatus(true, false, enforced, fingerprint, licensee, expiresAt,
                        features, "FINGERPRINT_MISMATCH");
            }
            if (StringUtils.hasText(expiresAt)) {
                Instant expiry = Instant.parse(expiresAt);
                if (expiry.isBefore(Instant.now())) {
                    return new LicenseStatus(true, false, enforced, fingerprint, licensee, expiresAt,
                            features, "EXPIRED");
                }
            }
            return new LicenseStatus(true, true, false, fingerprint, licensee, expiresAt, features, "OK");
        } catch (DateTimeParseException ex) {
            return invalid(fingerprint, "INVALID");
        } catch (Exception ex) {
            log.warn("授权校验异常：{}", ex.toString());
            return invalid(fingerprint, "INVALID");
        }
    }

    private LicenseStatus invalid(String fingerprint, String reason) {
        return new LicenseStatus(true, false, props.getLicense().isEnforced(), fingerprint,
                "", "", List.of(), reason);
    }

    private boolean verify(byte[] data, byte[] signature) throws Exception {
        byte[] raw = Base64.getDecoder().decode(props.getLicense().getPublicKey().trim());
        if (raw.length != 32) {
            throw new IllegalStateException("Ed25519 公钥必须是 32 字节（当前 " + raw.length + "）");
        }
        byte[] spki = new byte[ED25519_SPKI_PREFIX.length + raw.length];
        System.arraycopy(ED25519_SPKI_PREFIX, 0, spki, 0, ED25519_SPKI_PREFIX.length);
        System.arraycopy(raw, 0, spki, ED25519_SPKI_PREFIX.length, raw.length);
        PublicKey publicKey = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(publicKey);
        verifier.update(data);
        return verifier.verify(signature);
    }

    // ------------------------------------------------------------------ 文件

    private Path licenseFile() {
        String configured = props.getLicense().getFile();
        if (StringUtils.hasText(configured)) {
            return Path.of(configured);
        }
        String dataDir = props.getDataDir() == null || props.getDataDir().isBlank()
                ? System.getProperty("user.home") + "/.aida" : props.getDataDir();
        return Path.of(dataDir, "license", "license.key");
    }

    private String readLicenseFile() {
        Path file = licenseFile();
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            log.warn("读取授权文件失败：{}", ex.toString());
            return null;
        }
    }

    private void writeLicenseFile(String text) {
        Path file = licenseFile();
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("写入授权文件失败：" + ex.getMessage(), ex);
        }
    }
}
