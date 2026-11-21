package com.aida.knowledge;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import com.aida.knowledge.api.dto.FileDtos;
import com.aida.knowledge.service.FileService;
import com.aida.knowledge.storage.FileStorage;
import com.aida.knowledge.storage.StorageConfiguration;
import com.aida.knowledge.store.FileObjectMapper;
import com.aida.knowledge.store.KbDocumentMapper;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.taskbus.TaskBus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 上传配置写错时的行为（M3 加固）。
 *
 * <p>真实踩坑：`.env` 里 `AIDA_MINIO_ENDPOINT=127.0.0.1:9000`（漏了 `http://`），
 * `URI.create` 不报错，AWS SDK 在 `endpointOverride` 抛 NPE，整个 Spring 上下文起不来。
 * 上传是可选能力，配置写错只应该让"上传不可用"，而不是让后端不启动。</p>
 */
class StorageConfigurationTest {

    private AidaProperties propsWithEndpoint(String endpoint, String accessKey, String secretKey) {
        AidaProperties props = new AidaProperties();
        props.getUpload().setMode("minio");
        props.getUpload().getMinio().setEndpoint(endpoint);
        props.getUpload().getMinio().setAccessKey(accessKey);
        props.getUpload().getMinio().setSecretKey(secretKey);
        return props;
    }

    @Test
    @DisplayName("endpoint 漏了协议：降级为不可用存储，不抛异常、不阻止启动")
    void missingSchemeFallsBackInsteadOfCrashing() {
        FileStorage storage = new StorageConfiguration().fileStorage(
                propsWithEndpoint("127.0.0.1:9000", "key", "secret"));

        assertThat(storage.mode()).isEqualTo("UNAVAILABLE");
    }

    @Test
    @DisplayName("还留着 CHANGE_ME 占位符：同样降级，而不是连到奇怪主机")
    void placeholderFallsBack() {
        FileStorage storage = new StorageConfiguration().fileStorage(
                propsWithEndpoint("CHANGE_ME_minio_url", "key", "secret"));
        assertThat(storage.mode()).isEqualTo("UNAVAILABLE");
    }

    @Test
    @DisplayName("mode 写错（既不是 minio 也不是 local）仍然启动失败")
    void unknownModeStillFailsFast() {
        AidaProperties props = new AidaProperties();
        props.getUpload().setMode("s3");
        assertThatThrownBy(() -> new StorageConfiguration().fileStorage(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("只支持 minio / local");
    }

    @Test
    @DisplayName("不可用存储上的上传请求给出明确错误码与原因")
    void unavailableStorageReportsClearError() {
        FileStorage storage = new StorageConfiguration().fileStorage(
                propsWithEndpoint("localhost:9000", "key", "secret"));
        FileService service = new FileService(storage, mock(FileObjectMapper.class),
                mock(KbDocumentMapper.class), mock(SoftDeleteService.class),
                propsWithEndpoint("localhost:9000", "key", "secret"), mock(TaskBus.class),
                mock(org.springframework.context.ApplicationEventPublisher.class));

        assertThatThrownBy(() -> service.presign("alice",
                new FileDtos.PresignRequest("a.md", 10, "text/markdown", "")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("对象存储未就绪")
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.FILE_STORAGE_ERROR);
    }
}
