package com.aida.license;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 授权校验（M5-P6）。
 *
 * <p>授权是"离线可用"的能力：没有网络、没有授权服务器，只有一对 Ed25519 密钥。
 * 所以测试必须覆盖三条失效路径——签名/格式、指纹、过期——它们都会让应用进入
 * 只读模式，而不是启动失败。</p>
 */
class FileLicenseServiceTest {

    private static final String SPKI_PREFIX = "302a300506032b6570032100";

    @TempDir
    Path tempDir;

    static {
        // 单测不读注册表：CI/沙箱里 reg.exe 可能被策略禁用，指纹走网卡回退更稳定
        System.setProperty("aida.fingerprint.mode", "mac");
    }

    @Test
    @DisplayName("未激活 → 只读；激活后 → 已授权；重启后仍有效")
    void activateAndPersist() throws Exception {
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        FileLicenseService service = service(pair);
        service.load();

        LicenseStatus initial = service.status();
        assertThat(initial.licensed()).isFalse();
        assertThat(initial.readOnly()).isTrue();
        assertThat(initial.reason()).isEqualTo("NO_LICENSE");

        String license = sign(pair,
                payload(HardwareFingerprint.current(), Instant.now().plusSeconds(86400)));
        LicenseStatus activated = service.activate(license);
        assertThat(activated.licensed()).isTrue();
        assertThat(activated.readOnly()).isFalse();
        assertThat(activated.reason()).isEqualTo("OK");
        assertThat(activated.licensee()).isEqualTo("测试企业");
        assertThat(Files.isRegularFile(tempDir.resolve("license").resolve("license.key"))).isTrue();

        // 新实例 = 重启后从磁盘读回
        FileLicenseService restarted = service(pair);
        assertThat(restarted.status().licensed()).isTrue();
        restarted.deactivate();
        assertThat(restarted.status().licensed()).isFalse();
    }

    @Test
    @DisplayName("过期的授权被拒绝，并给出可区分的错误码")
    void expiredIsRejected() throws Exception {
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        FileLicenseService service = service(pair);

        String expired = sign(pair,
                payload(HardwareFingerprint.current(), Instant.now().minusSeconds(3600)));
        assertThatThrownBy(() -> service.activate(expired))
                .isInstanceOf(BizException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.LICENSE_EXPIRED);
    }

    @Test
    @DisplayName("换机器后指纹不符 → 拒绝激活")
    void fingerprintMismatchIsRejected() throws Exception {
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        FileLicenseService service = service(pair);

        String otherMachine = sign(pair, payload("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF", null));
        assertThatThrownBy(() -> service.activate(otherMachine))
                .isInstanceOf(BizException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.LICENSE_FINGERPRINT_MISMATCH);
    }

    @Test
    @DisplayName("改一个字符就验签失败（不能靠改 payload 续期）")
    void tamperedPayloadIsRejected() throws Exception {
        KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        FileLicenseService service = service(pair);
        String license = sign(pair, payload(HardwareFingerprint.current(), null));

        String[] parts = license.substring("AIDA1.".length()).split("\\.");
        String tamperedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"v\":1,\"fingerprint\":\"*\",\"licensee\":\"黑客\"}"
                        .getBytes(StandardCharsets.UTF_8));
        String tampered = "AIDA1." + tamperedPayload + "." + parts[1];
        assertThatThrownBy(() -> service.activate(tampered))
                .isInstanceOf(BizException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.LICENSE_INVALID);
    }

    // ------------------------------------------------------------------ 工具

    private FileLicenseService service(KeyPair pair) {
        AidaProperties props = new AidaProperties();
        props.getLicense().setEnabled(true);
        props.getLicense().setEnforced(true);
        props.getLicense().setPublicKey(Base64.getEncoder().encodeToString(rawPublic(pair)));
        props.setDataDir(tempDir.toString());
        FileLicenseService service = new FileLicenseService(props, new ObjectMapper());
        service.load();
        return service;
    }

    private static byte[] rawPublic(KeyPair pair) {
        byte[] encoded = pair.getPublic().getEncoded();
        byte[] prefix = HexFormat.of().parseHex(SPKI_PREFIX);
        byte[] raw = new byte[32];
        System.arraycopy(encoded, prefix.length, raw, 0, 32);
        return raw;
    }

    private static String payload(String fingerprint, Instant expiresAt) {
        String json = "{\"v\":1,\"fingerprint\":\"" + fingerprint
                + "\",\"licensee\":\"测试企业\""
                + (expiresAt == null ? "" : ",\"expiresAt\":\"" + expiresAt + "\"")
                + ",\"features\":[\"pro\"]}";
        return json;
    }

    private static String sign(KeyPair pair, String payload) throws Exception {
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(encoded.getBytes(StandardCharsets.US_ASCII));
        return "AIDA1." + encoded + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign());
    }
}
