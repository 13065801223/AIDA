package com.aida.chat;

import com.aida.chat.service.AttachmentService;
import com.aida.chat.store.ChatAttachmentEntity;
import com.aida.chat.store.ChatAttachmentMapper;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.event.FileCompletedEvent;
import com.aida.config.AidaProperties;
import com.aida.knowledge.store.FileObjectEntity;
import com.aida.knowledge.store.FileObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 聊天附件的校验与绑定（M3.5 P0）。
 *
 * <p>重点在"拒绝"而不是"成功"：附件是用户直接喂给模型的内容，
 * 条数、大小、类型、归属任何一条漏掉，都会变成一次不可控的提示词注入或内存问题。</p>
 */
class AttachmentServiceTest {

    private ChatAttachmentMapper attachments;
    private FileObjectMapper files;
    private AttachmentService service;

    @BeforeEach
    void setUp() {
        attachments = mock(ChatAttachmentMapper.class);
        files = mock(FileObjectMapper.class);
        AidaProperties props = new AidaProperties();
        props.getChat().setMaxAttachments(4);
        props.getChat().setImageMaxBytes(10L * 1024 * 1024);
        props.getChat().setDocumentMaxBytes(20L * 1024 * 1024);
        service = new AttachmentService(attachments, files, props);
    }

    @Test
    @DisplayName("超过 4 个附件直接拒绝，且说明上限")
    void rejectsTooMany() {
        List<AttachmentService.Input> inputs = List.of(
                new AttachmentService.Input("f1", "image", null),
                new AttachmentService.Input("f2", "image", null),
                new AttachmentService.Input("f3", "image", null),
                new AttachmentService.Input("f4", "image", null),
                new AttachmentService.Input("f5", "image", null));

        assertThatThrownBy(() -> service.bind("m1", "alice", inputs))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最多 4 个")
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.ATTACHMENT_TOO_MANY);
        verify(attachments, never()).insert(any(ChatAttachmentEntity.class));
    }

    @Test
    @DisplayName("同一条消息重复引用同一个文件：拒绝（否则模型会收到两份同样的内容）")
    void rejectsDuplicateFile() {
        assertThatThrownBy(() -> service.bind("m1", "alice", List.of(
                new AttachmentService.Input("f1", "image", null),
                new AttachmentService.Input("f1", "image", null))))
                .hasMessageContaining("重复");
    }

    @Test
    @DisplayName("文件还没传完（UPLOADING）不能作为附件")
    void rejectsUnfinishedUpload() {
        FileObjectEntity file = file("f1", "shot.png", 1000L, "UPLOADING");
        when(files.selectById("f1")).thenReturn(file);

        assertThatThrownBy(() -> service.bind("m1", "alice",
                List.of(new AttachmentService.Input("f1", "image", null))))
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.ATTACHMENT_NOT_READY);
    }

    @Test
    @DisplayName("知识库用途上传的文件不能当聊天附件（用途在服务端判定）")
    void rejectsKnowledgeFile() {
        FileObjectEntity file = file("f1", "spec.pdf", 1000L, "COMPLETE");
        file.setPurpose("KB");
        when(files.selectById("f1")).thenReturn(file);

        assertThatThrownBy(() -> service.bind("m1", "alice",
                List.of(new AttachmentService.Input("f1", "pdf", null))))
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.ATTACHMENT_TYPE_NOT_ALLOWED);
    }

    @Test
    @DisplayName("图片超过 10MB 时拒绝，并给出实际大小")
    void rejectsOversizedImage() {
        FileObjectEntity file = file("f1", "huge.png", 12L * 1024 * 1024, "COMPLETE");
        when(files.selectById("f1")).thenReturn(file);

        assertThatThrownBy(() -> service.bind("m1", "alice",
                List.of(new AttachmentService.Input("f1", "image", null))))
                .hasMessageContaining("图片上限")
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.ATTACHMENT_TOO_LARGE);
    }

    @Test
    @DisplayName("前端声明的类型与扩展名不符：拒绝（不猜哪个是对的）")
    void rejectsKindMismatch() {
        FileObjectEntity file = file("f1", "shot.png", 1000L, "COMPLETE");
        when(files.selectById("f1")).thenReturn(file);

        assertThatThrownBy(() -> service.bind("m1", "alice",
                List.of(new AttachmentService.Input("f1", "pdf", null))))
                .hasMessageContaining("不一致");
    }

    @Test
    @DisplayName("正常绑定：DRAFT 变 BOUND，补齐 messageId / 顺序 / caption")
    void bindsDraftToMessage() {
        FileObjectEntity image = file("f1", "shot.png", 1000L, "COMPLETE");
        FileObjectEntity pdf = file("f2", "报告.pdf", 2000L, "COMPLETE");
        when(files.selectById("f1")).thenReturn(image);
        when(files.selectById("f2")).thenReturn(pdf);
        ChatAttachmentEntity draft = new ChatAttachmentEntity();
        draft.setId("a1");
        draft.setFileId("f1");
        draft.setName("shot.png");
        draft.setKind("image");
        draft.setStatus("DRAFT");
        when(attachments.selectOne(any())).thenReturn(draft, (ChatAttachmentEntity) null);

        List<ChatAttachmentEntity> rows = service.bind("m1", "alice", List.of(
                new AttachmentService.Input("f1", "image", "这张图"),
                new AttachmentService.Input("f2", null, null)));

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).getStatus()).isEqualTo("BOUND");
        assertThat(rows.get(0).getMessageId()).isEqualTo("m1");
        assertThat(rows.get(0).getCaption()).isEqualTo("这张图");
        assertThat(rows.get(1).getSortNo()).isEqualTo(1);
        verify(attachments).updateById(draft);
        ArgumentCaptor<ChatAttachmentEntity> inserted =
                ArgumentCaptor.forClass(ChatAttachmentEntity.class);
        verify(attachments).insert(inserted.capture());
        assertThat(inserted.getValue().getKind()).isEqualTo("pdf");
        assertThat(inserted.getValue().getStatus()).isEqualTo("BOUND");
    }

    @Test
    @DisplayName("历史占位符：图片/文档 + caption 拼接")
    void placeholderTextDegradesToMarkers() {
        ChatAttachmentEntity image = new ChatAttachmentEntity();
        image.setKind("image");
        image.setName("shot.png");
        image.setCaption("登录报错");
        ChatAttachmentEntity doc = new ChatAttachmentEntity();
        doc.setKind("pdf");
        doc.setName("报告.pdf");

        String text = service.placeholderText(List.of(image, doc));

        assertThat(text).isEqualTo("[图片: shot.png — 登录报错]\n[文档: 报告.pdf]");
    }

    @Test
    @DisplayName("上传完成事件只对 CHAT 用途建草稿；KB 的文档不在这里留痕")
    void draftOnlyForChatPurpose() {
        service.onFileCompleted(new FileCompletedEvent("f1", "alice", "KB", "a.pdf",
                "application/pdf", 100, "pdf"));
        verify(attachments, never()).insert(any(ChatAttachmentEntity.class));

        service.onFileCompleted(new FileCompletedEvent("f2", "alice", "CHAT", "shot.png",
                "image/png", 100, "png"));
        ArgumentCaptor<ChatAttachmentEntity> captor =
                ArgumentCaptor.forClass(ChatAttachmentEntity.class);
        verify(attachments).insert(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("DRAFT");
        assertThat(captor.getValue().getKind()).isEqualTo("image");
        assertThat(captor.getValue().getMessageId()).isNull();
    }

    @Test
    @DisplayName("不支持的扩展名不会留下草稿（upload 白名单已拦，这里再兜一层）")
    void draftIgnoresUnknownKind() {
        service.onFileCompleted(new FileCompletedEvent("f3", "alice", "CHAT", "a.zip",
                "application/zip", 100, "zip"));
        verify(attachments, never()).insert(any(ChatAttachmentEntity.class));
    }

    private FileObjectEntity file(String id, String name, long size, String status) {
        FileObjectEntity row = new FileObjectEntity();
        row.setId(id);
        row.setUserId("alice");
        row.setObjectKey("alice/202611/" + id);
        row.setName(name);
        row.setSizeBytes(size);
        row.setStorage("LOCAL");
        row.setStatus(status);
        row.setPurpose("CHAT");
        return row;
    }
}
