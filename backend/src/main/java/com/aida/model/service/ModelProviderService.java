package com.aida.model.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.model.api.dto.ModelRequest;
import com.aida.model.api.dto.ModelView;
import com.aida.model.domain.CryptoService;
import com.aida.model.store.ModelProviderEntity;
import com.aida.model.store.ModelProviderMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 模型供应商配置（SPEC §3.4 + §9.3）。
 *
 * <p>三条不可退让的规则：</p>
 * <ol>
 *   <li>{@code apiKey} 只写不读：接口只返回 {@code sk-****abcd}；</li>
 *   <li>AAD 绑定 {@code id|baseUrl}，改 baseUrl 必须重新加密，否则解密失败；</li>
 *   <li>解密只发生在发起 run 的那一刻，密钥经回环传给 agent，不落盘、不缓存。</li>
 * </ol>
 */
@Service
public class ModelProviderService {

    private static final Logger log = LoggerFactory.getLogger(ModelProviderService.class);

    private final ModelProviderMapper mapper;
    private final CryptoService cryptoService;
    private final SoftDeleteService softDeleteService;
    private final com.aida.config.AidaProperties props;

    public ModelProviderService(ModelProviderMapper mapper, CryptoService cryptoService,
                                SoftDeleteService softDeleteService,
                                com.aida.config.AidaProperties props) {
        this.mapper = mapper;
        this.cryptoService = cryptoService;
        this.softDeleteService = softDeleteService;
        this.props = props;
    }

    // ------------------------------------------------------------------ 读

    public List<ModelProviderEntity> listAll() {
        return mapper.selectList(Wrappers.<ModelProviderEntity>lambdaQuery()
                .orderByDesc(ModelProviderEntity::getDefaultProvider)
                .orderByAsc(ModelProviderEntity::getCreatedAt));
    }

    public ModelView toView(ModelProviderEntity entity) {
        return new ModelView(
                entity.getId(), entity.getName(), entity.getPurpose(), entity.getBaseUrl(),
                entity.getModel(), entity.getTemperature(), entity.getMaxTokens(),
                Boolean.TRUE.equals(entity.getDefaultProvider()),
                Boolean.TRUE.equals(entity.getFallbackProvider()),
                Boolean.TRUE.equals(entity.getEnabled()),
                // apiKey 只回脱敏值：明文与密文都不出现在任何响应里
                maskKey(entity),
                entity.getCreatedAt(), entity.getUpdatedAt());
    }

    private String maskKey(ModelProviderEntity entity) {
        try {
            String plain = cryptoService.decrypt(entity.getApiKeyEnc(), aad(entity.getId(), entity.getBaseUrl()));
            return CryptoService.mask(plain);
        } catch (RuntimeException ex) {
            // 主密钥换过：不报错，提示"需要重填"，避免设置页整页 500
            return "";
        }
    }

    // ------------------------------------------------------------------ 写

    public ModelProviderEntity create(ModelRequest request) {
        String id = Ulid.next();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        ModelProviderEntity entity = new ModelProviderEntity();
        entity.setId(id);
        entity.setName(request.name());
        entity.setPurpose(defaultIfBlank(request.purpose(), "chat"));
        entity.setBaseUrl(request.baseUrl());
        entity.setModel(request.model());
        entity.setTemperature(request.temperature() == null ? new BigDecimal("0.30") : request.temperature());
        entity.setMaxTokens(request.maxTokens() == null ? 0 : request.maxTokens());
        entity.setDefaultProvider(Boolean.TRUE.equals(request.isDefault()));
        entity.setFallbackProvider(Boolean.TRUE.equals(request.isFallback()));
        entity.setEnabled(request.enabled() == null || request.enabled());
        entity.setApiKeyEnc(cryptoService.encrypt(nullToEmpty(request.apiKey()), aad(id, request.baseUrl())));
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        mapper.insert(entity);

        if (Boolean.TRUE.equals(entity.getDefaultProvider())) {
            clearOtherDefaults(id);
        }
        log.info("模型配置已创建：id={} name={} model={} baseUrl={}",
                id, entity.getName(), entity.getModel(), entity.getBaseUrl());
        return entity;
    }

    public ModelProviderEntity update(String id, ModelRequest request) {
        ModelProviderEntity entity = requireById(id);
        String oldAad = aad(entity.getId(), entity.getBaseUrl());
        String newBaseUrl = request.baseUrl() == null ? entity.getBaseUrl() : request.baseUrl();

        entity.setName(request.name() == null ? entity.getName() : request.name());
        entity.setPurpose(defaultIfBlank(request.purpose(), entity.getPurpose()));
        entity.setModel(request.model() == null ? entity.getModel() : request.model());
        entity.setBaseUrl(newBaseUrl);
        if (request.temperature() != null) {
            entity.setTemperature(request.temperature());
        }
        if (request.maxTokens() != null) {
            entity.setMaxTokens(request.maxTokens());
        }
        if (request.isDefault() != null) {
            entity.setDefaultProvider(request.isDefault());
        }
        if (request.isFallback() != null) {
            entity.setFallbackProvider(request.isFallback());
        }
        if (request.enabled() != null) {
            entity.setEnabled(request.enabled());
        }

        String newKey = request.apiKey();
        boolean keyChanged = newKey != null && !newKey.isBlank();
        if (keyChanged || !newBaseUrl.equals(aadBase(oldAad))) {
            // 新 Key 直接用；只改 baseUrl 时先按旧 AAD 解出明文再按新 AAD 重新加密
            String plain = keyChanged ? newKey : cryptoService.decrypt(entity.getApiKeyEnc(), oldAad);
            entity.setApiKeyEnc(cryptoService.encrypt(plain, aad(entity.getId(), newBaseUrl)));
        }
        entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        mapper.updateById(entity);

        if (Boolean.TRUE.equals(entity.getDefaultProvider())) {
            clearOtherDefaults(id);
        }
        log.info("模型配置已更新：id={} keyChanged={}", id, keyChanged);
        return entity;
    }

    public void delete(String id, String operator) {
        requireById(id);
        softDeleteService.markDeleted(SoftDeleteTable.MODEL_PROVIDER, id, operator);
    }

    // ------------------------------------------------------------------ 运行时

    /**
     * 为一次 run 选模型并解密。
     *
     * <p>优先 {@code is_default=1}，否则取第一个启用的 chat 模型。找不到直接抛
     * {@code MODEL_NOT_CONFIGURED}，让前端跳到设置页，而不是等到 agent 报 500。</p>
     */
    public RuntimeModel resolveForRun() {
        ModelProviderEntity entity = mapper.selectOne(Wrappers.<ModelProviderEntity>lambdaQuery()
                .eq(ModelProviderEntity::getEnabled, true)
                .eq(ModelProviderEntity::getPurpose, "chat")
                .orderByDesc(ModelProviderEntity::getDefaultProvider)
                .orderByAsc(ModelProviderEntity::getCreatedAt)
                .last("LIMIT 1"));
        if (entity == null) {
            throw new BizException(ErrorCode.MODEL_NOT_CONFIGURED);
        }
        String apiKey = cryptoService.decrypt(entity.getApiKeyEnc(), aad(entity.getId(), entity.getBaseUrl()));
        return new RuntimeModel(entity.getId(), entity.getBaseUrl(), apiKey, entity.getModel(),
                entity.getTemperature() == null ? 0.3 : entity.getTemperature().doubleValue(),
                entity.getMaxTokens() == null ? 0 : entity.getMaxTokens());
    }

    public record RuntimeModel(String id, String baseUrl, String apiKey, String model,
                               double temperature, int maxTokens) {
    }

    /**
     * 解析 embedding 模型（M3）。
     *
     * <p>顺序：库里 {@code purpose=embedding} 且启用的行 → 环境变量兜底
     * （{@code AIDA_KB_EMBED_*}）→ 都没有则返回 null，由调用方给出"未配置"的明确错误。</p>
     *
     * <p>为什么允许 null 而不是抛异常：知识库是可选能力，没配 embedding 时
     * 聊天与工具必须照常工作，只有上传解析会失败。</p>
     */
    public RuntimeModel resolveForEmbedding() {
        ModelProviderEntity entity = mapper.selectOne(Wrappers.<ModelProviderEntity>lambdaQuery()
                .eq(ModelProviderEntity::getEnabled, true)
                .eq(ModelProviderEntity::getPurpose, "embedding")
                .orderByDesc(ModelProviderEntity::getDefaultProvider)
                .orderByAsc(ModelProviderEntity::getCreatedAt)
                .last("LIMIT 1"));
        if (entity != null) {
            String apiKey = cryptoService.decrypt(entity.getApiKeyEnc(), aad(entity.getId(), entity.getBaseUrl()));
            return new RuntimeModel(entity.getId(), entity.getBaseUrl(), apiKey, entity.getModel(), 0, 0);
        }
        com.aida.config.AidaProperties.Embedding fallback = props.getKnowledge().getEmbedding();
        if (fallback != null && fallback.getModel() != null && !fallback.getModel().isBlank()) {
            return new RuntimeModel(null, fallback.getBaseUrl(), fallback.getApiKey(),
                    fallback.getModel(), 0, 0);
        }
        return null;
    }

    private ModelProviderEntity requireById(String id) {
        ModelProviderEntity entity = mapper.selectById(id);
        if (entity == null) {
            throw new BizException(ErrorCode.MODEL_NOT_CONFIGURED);
        }
        return entity;
    }

    private void clearOtherDefaults(String keepId) {
        List<ModelProviderEntity> others = mapper.selectList(
                Wrappers.<ModelProviderEntity>lambdaQuery()
                        .eq(ModelProviderEntity::getDefaultProvider, true)
                        .ne(ModelProviderEntity::getId, keepId));
        for (ModelProviderEntity other : others) {
            other.setDefaultProvider(false);
            mapper.updateById(other);
        }
    }

    private static String aad(String id, String baseUrl) {
        return id + "|" + (baseUrl == null ? "" : baseUrl);
    }

    /** 从 AAD 里取出 baseUrl 部分，用于判断 baseUrl 是否变化。 */
    private static String aadBase(String aad) {
        int index = aad == null ? -1 : aad.indexOf('|');
        return index < 0 ? "" : aad.substring(index + 1);
    }

    private static String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
