package com.aida.model.domain;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * API Key 加解密（AES-256-GCM，SPEC §9.3）。
 *
 * <ul>
 *   <li>随机 IV 12 字节，与密文同存：{@code base64(iv || ciphertext || tag)}；</li>
 *   <li>AAD 绑定 {@code id + "|" + baseUrl}，防止把密文换绑到别的端点；</li>
 *   <li>密钥不落库、不进日志、不回前端；解密只发生在发起 run 的那一刻。</li>
 * </ul>
 */
@Service
public class CryptoService {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final MasterKeyProvider keyProvider;
    private final SecureRandom random = new SecureRandom();

    public CryptoService(MasterKeyProvider keyProvider) {
        this.keyProvider = keyProvider;
    }

    public String encrypt(String plaintext, String aad) {
        if (plaintext == null) {
            plaintext = "";
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(keyProvider.key().getEncoded(), "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "API Key 加密失败");
        }
    }

    public String decrypt(String encoded, String aad) {
        if (encoded == null || encoded.isBlank()) {
            return "";
        }
        try {
            byte[] combined = Base64.getDecoder().decode(encoded);
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, IV_BYTES);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE,
                    new SecretKeySpec(keyProvider.key().getEncoded(), "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            byte[] plain = cipher.doFinal(combined, IV_BYTES, combined.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception ex) {
            // 换过主密钥或换过 baseUrl 都会到这里：让用户重填，不要静默降级
            throw new BizException(ErrorCode.MODEL_KEY_INVALID);
        }
    }

    /**
     * 脱敏展示：{@code sk-****abcd}。长度不足时退化为全掩码，绝不暴露可枚举前缀。
     */
    public static String mask(String apiKey) {
        if (apiKey == null || apiKey.isEmpty()) {
            return "";
        }
        if (apiKey.length() <= 8) {
            return "****";
        }
        String prefix = apiKey.startsWith("sk-") ? "sk-" : "";
        return prefix + "****" + apiKey.substring(apiKey.length() - 4);
    }
}
