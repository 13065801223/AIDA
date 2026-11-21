package com.aida.knowledge;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.config.AidaProperties;
import com.aida.knowledge.api.dto.FileDtos;
import com.aida.knowledge.service.FileService;
import com.aida.knowledge.storage.FileStorage;
import com.aida.knowledge.store.FileObjectEntity;
import com.aida.knowledge.store.FileObjectMapper;
import com.aida.knowledge.store.KbDocumentEntity;
import com.aida.knowledge.store.KbDocumentMapper;
import com.aida.taskbus.TaskBus;
import com.aida.taskbus.TaskTopics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 上传编排的边界：objectKey 生成、分片完整性、大小校验、投递解析。
 *
 * <p>这些都不需要真的起 MinIO：存储层是接口，mock 掉它反而更容易造出
 * "少一片""大小不一致"这类只有线上才会遇到的情况。</p>
 */
class FileServiceTest {

    private FileStorage storage;
    private FileObjectMapper files;
    private KbDocumentMapper documents;
    private TaskBus bus;
    private org.springframework.context.ApplicationEventPublisher events;
    private FileService service;

    @BeforeEach
    void setUp() {
        storage = mock(FileStorage.class);
        files = mock(FileObjectMapper.class);
        documents = mock(KbDocumentMapper.class);
        bus = mock(TaskBus.class);
        events = mock(org.springframework.context.ApplicationEventPublisher.class);
        AidaProperties props = new AidaProperties();
        props.getUpload().setAllowTypes("pdf,docx,md,txt,py");
        props.getUpload().setPartSizeBytes(8 * 1024 * 1024);
        props.getUpload().setMaxSizeBytes(2L * 1024 * 1024 * 1024);
        props.getUpload().setMaxParts(2048);
        when(storage.mode()).thenReturn("LOCAL");
        when(storage.beginUpload(anyString(), any())).thenReturn("local");
        when(storage.presignPart(anyString(), anyString(), anyInt())).thenReturn(null);
        service = new FileService(storage, files, documents, mock(SoftDeleteService.class), props, bus, events);
    }

    @Test
    @DisplayName("objectKey 由后端生成 {userId}/{yyyyMM}/{ulid}，前端无法指定")
    void presignGeneratesObjectKey() {
        FileDtos.PresignResponse response = service.presign("alice",
                new FileDtos.PresignRequest("报告.pdf", 20L * 1024 * 1024, "application/pdf", ""));

        assertThat(response.objectKey()).matches("alice/\\d{6}/[0-9A-HJKMNP-TV-Z]{26}");
        assertThat(response.totalParts()).isEqualTo(3); // 8MB 一片
        assertThat(response.parts()).hasSize(3);
        assertThat(response.parts().get(0).url())
                .isEqualTo("/api/v1/files/" + response.fileId() + "/parts/1");

        ArgumentCaptor<FileObjectEntity> captor = ArgumentCaptor.forClass(FileObjectEntity.class);
        verify(files).insert(captor.capture());
        assertThat(captor.getValue().getUserId()).isEqualTo("alice");
        assertThat(captor.getValue().getStatus()).isEqualTo("UPLOADING");
    }

    @Test
    @DisplayName("userId 里的特殊字符不会写进对象键（防目录穿越/奇怪 key）")
    void objectKeySanitizesUser() {
        FileDtos.PresignResponse response = service.presign("a b/c@d",
                new FileDtos.PresignRequest("a.md", 10, "text/markdown", ""));
        assertThat(response.objectKey()).startsWith("a_b_c_d/");
        assertThat(response.objectKey()).doesNotContain("..");
    }

    @Test
    @DisplayName("不允许的类型在 presign 阶段就拒绝（不是等到解析才失败）")
    void rejectsUnsupportedType() {
        assertThatThrownBy(() -> service.presign("alice",
                new FileDtos.PresignRequest("photo.png", 100, "image/png", "")))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.KB_TYPE_NOT_ALLOWED);
    }

    @Test
    @DisplayName("超过上限的文件拒绝")
    void rejectsTooLarge() {
        assertThatThrownBy(() -> service.presign("alice",
                new FileDtos.PresignRequest("big.pdf", 3L * 1024 * 1024 * 1024, "application/pdf", "")))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.KB_TOO_LARGE);
    }

    @Test
    @DisplayName("缺片时拒绝 complete，且不会投递解析任务")
    void completeRejectsMissingParts() {
        when(files.selectById("f1")).thenReturn(row("f1", 2));
        assertThatThrownBy(() -> service.complete("f1", "alice",
                List.of(new FileDtos.CompletePart(1, ""))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("分片不完整");
        verify(bus, never()).publish(anyString(), any(), any());
    }

    @Test
    @DisplayName("大小不一致时删掉半成品并标记 ABORTED")
    void completeRejectsSizeMismatch() {
        FileObjectEntity row = row("f2", 1);
        when(files.selectById("f2")).thenReturn(row);
        when(storage.sizeOf(anyString())).thenReturn(50L); // 声明 100，实际 50

        assertThatThrownBy(() -> service.complete("f2", "alice",
                List.of(new FileDtos.CompletePart(1, ""))))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.FILE_UPLOAD_INCOMPLETE);
        assertThat(row.getStatus()).isEqualTo("ABORTED");
        verify(storage).delete(anyString());
        verify(bus, never()).publish(anyString(), any(), any());
    }

    @Test
    @DisplayName("正常 complete：落文档 PENDING 并投递 kb.ingest")
    void completePublishesIngest() {
        FileObjectEntity row = row("f3", 2);
        when(files.selectById("f3")).thenReturn(row);
        when(storage.sizeOf(anyString())).thenReturn(200L);

        FileDtos.CompleteResponse response = service.complete("f3", "alice",
                List.of(new FileDtos.CompletePart(1, ""), new FileDtos.CompletePart(2, "")));

        verify(storage).completeUpload(eq(row.getObjectKey()), eq("local"), any());
        ArgumentCaptor<KbDocumentEntity> doc = ArgumentCaptor.forClass(KbDocumentEntity.class);
        verify(documents).insert(doc.capture());
        assertThat(doc.getValue().getStatus()).isEqualTo("PENDING");
        assertThat(doc.getValue().getUserId()).isEqualTo("alice");
        assertThat(response.documentId()).isEqualTo(doc.getValue().getId());

        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(bus).publish(eq(TaskTopics.KB_INGEST), eq("kb:" + response.documentId()), payload.capture());
        assertThat(payload.getValue()).containsEntry("documentId", response.documentId());
    }

    @Test
    @DisplayName("别人的文件一律当作不存在（不泄露是否存在）")
    void otherUserCannotAccess() {
        when(files.selectById("f4")).thenReturn(row("f4", 1));
        assertThatThrownBy(() -> service.state("f4", "bob"))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.FILE_NOT_FOUND);
    }

    // ------------------------------------------------------------------ M3.5 聊天附件

    @Test
    @DisplayName("聊天白名单与知识库白名单分开：png 能当附件，但不能进知识库")
    void chatWhitelistIsSeparate() {
        FileDtos.PresignResponse ok = service.presign("alice",
                new FileDtos.PresignRequest("shot.png", 1024, "image/png", "", "CHAT"));
        assertThat(ok.fileId()).isNotBlank();

        assertThatThrownBy(() -> service.presign("alice",
                new FileDtos.PresignRequest("shot.png", 1024, "image/png", "", "KB")))
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.KB_TYPE_NOT_ALLOWED);
    }

    @Test
    @DisplayName("聊天图片超过 10MB 在 presign 阶段就拒绝（不等到 agent 才失败）")
    void chatImageTooLarge() {
        assertThatThrownBy(() -> service.presign("alice",
                new FileDtos.PresignRequest("shot.png", 12L * 1024 * 1024, "image/png", "", "CHAT")))
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.ATTACHMENT_TOO_LARGE);
    }

    @Test
    @DisplayName("未知用途直接拒绝，不静默按 KB 处理")
    void rejectsUnknownPurpose() {
        assertThatThrownBy(() -> service.presign("alice",
                new FileDtos.PresignRequest("a.pdf", 100, "application/pdf", "", "WHATEVER")))
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }

    @Test
    @DisplayName("聊天附件 complete：不建文档、不投递解析，只发上传完成事件")
    void chatCompleteSkipsIngest() {
        FileObjectEntity row = chatRow("c1", "shot.png");
        when(files.selectById("c1")).thenReturn(row);
        when(storage.sizeOf(anyString())).thenReturn(100L);
        when(storage.readHead(anyString(), anyInt())).thenReturn(PNG);

        FileDtos.CompleteResponse response = service.complete("c1", "alice",
                List.of(new FileDtos.CompletePart(1, "")));

        assertThat(response.documentId()).isNull();
        verify(documents, never()).insert(any(KbDocumentEntity.class));
        verify(bus, never()).publish(anyString(), any(), any());
        ArgumentCaptor<com.aida.common.event.FileCompletedEvent> event =
                ArgumentCaptor.forClass(com.aida.common.event.FileCompletedEvent.class);
        verify(events).publishEvent(event.capture());
        assertThat(event.getValue().purpose()).isEqualTo("CHAT");
        assertThat(event.getValue().extension()).isEqualTo("png");
    }

    @Test
    @DisplayName("扩展名是 png 但内容不是图片：拒绝，并把半成品标 ABORTED 后删除")
    void chatRejectsFakeImage() {
        FileObjectEntity row = chatRow("c2", "shot.png");
        when(files.selectById("c2")).thenReturn(row);
        when(storage.sizeOf(anyString())).thenReturn(100L);
        when(storage.readHead(anyString(), anyInt())).thenReturn("MZ\u0000\u0000".getBytes());

        assertThatThrownBy(() -> service.complete("c2", "alice",
                List.of(new FileDtos.CompletePart(1, ""))))
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.ATTACHMENT_TYPE_NOT_ALLOWED);
        assertThat(row.getStatus()).isEqualTo("ABORTED");
        verify(storage).delete(anyString());
        verify(events, never()).publishEvent(any());
    }

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

    private FileObjectEntity chatRow(String id, String name) {
        FileObjectEntity row = row(id, 1);
        row.setName(name);
        row.setMime("image/png");
        row.setSizeBytes(100L);
        row.setPurpose("CHAT");
        return row;
    }

    private FileObjectEntity row(String id, int totalParts) {
        FileObjectEntity row = new FileObjectEntity();
        row.setId(id);
        row.setUserId("alice");
        row.setObjectKey("alice/202611/" + id);
        row.setName("a.md");
        row.setSizeBytes(totalParts * 100L);
        row.setStorage("LOCAL");
        row.setUploadId("local");
        row.setPartSize(8 * 1024 * 1024);
        row.setTotalParts(totalParts);
        row.setStatus("UPLOADING");
        return row;
    }
}
