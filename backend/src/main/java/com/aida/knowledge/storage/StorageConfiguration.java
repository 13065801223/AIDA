package com.aida.knowledge.storage;

import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 按 {@code aida.upload.mode} 选存储实现（SPEC §2.2 双 Profile）。
 *
 * <p>两种错误的处理刻意不同：</p>
 * <ul>
 *   <li><b>mode 写错</b>（既不是 minio 也不是 local）→ 直接启动失败，这是配置结构错了；</li>
 *   <li><b>mode 对但地址/凭证没配好</b> → 只把上传降级为不可用，后端照常启动。
 *       上传是可选能力，一个环境变量少写 {@code http://} 不该让聊天、计划、检索一起停摆。</li>
 * </ul>
 */
@Configuration
public class StorageConfiguration {

    private static final Logger log = LoggerFactory.getLogger(StorageConfiguration.class);

    @Bean
    public FileStorage fileStorage(AidaProperties props) {
        String mode = props.getUpload().getMode() == null ? "minio" : props.getUpload().getMode().trim().toLowerCase();
        FileStorage storage;
        if ("local".equals(mode)) {
            storage = new LocalFileStorage(props);
        } else if ("minio".equals(mode)) {
            try {
                MinioFileStorage minio = new MinioFileStorage(props);
                minio.ensureBucket();
                storage = minio;
            } catch (RuntimeException ex) {
                log.error("对象存储初始化失败，上传/下载不可用（其余功能正常）：{}", ex.getMessage());
                log.error("修复方式：配好 AIDA_MINIO_ENDPOINT（必须带 http:// 或 https://）、"
                        + "AIDA_MINIO_ACCESS_KEY、AIDA_MINIO_SECRET_KEY 后重启；"
                        + "或把 AIDA_UPLOAD_MODE 设为 local 改走本地盘");
                storage = new UnavailableFileStorage(ex.getMessage());
            }
        } else {
            throw new IllegalStateException("aida.upload.mode 只支持 minio / local，当前值：" + mode);
        }
        log.info("文件存储：mode={} impl={}", storage.mode(), storage.getClass().getSimpleName());
        return storage;
    }
}
