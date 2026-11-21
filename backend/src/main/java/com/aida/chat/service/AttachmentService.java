package com.aida.chat.service;

import com.aida.chat.domain.AttachmentKind;
import com.aida.chat.store.ChatAttachmentEntity;
import com.aida.chat.store.ChatAttachmentMapper;
import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.event.FileCompletedEvent;
import com.aida.config.AidaProperties;
import com.aida.knowledge.store.FileObjectEntity;
import com.aida.knowledge.store.FileObjectMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 聊天附件（M3.5 P0）。
 *
 * <p>两次校验，各有各的职责：</p>
 * <ol>
 *   <li><b>上传完成时</b>（{@link #onFileCompleted}）：按魔数校验真实类型，
 *       建一条 DRAFT 行——让"传了个改后缀的 exe"在校验阶段就被挡住；</li>
 *   <li><b>发送时</b>（{@link #bind}）：再校验归属、状态、数量与大小上限。
 *       这一道是权威的：DRAFT 行可能缺失（事件丢失、旧数据），不能把它当唯一凭据。</li>
 * </ol>
 *
 * <p>为什么不把字节或解析后的文本存进来：附件内容由 agent 通过内部流式接口现取，
 * 库里多存一份文本就等于多一个会过期、会被遗忘的真相源。</p>
 */
@Service
public class AttachmentService {

    private static final Logger log = LoggerFactory.getLogger(AttachmentService.class);

    private static final String STATUS_DRAFT = "DRAFT";
    private static final String STATUS_BOUND = "BOUND";
    private static final String PURPOSE_CHAT = "CHAT";

    private final ChatAttachmentMapper attachments;
    private final FileObjectMapper files;
    private final AidaProperties props;

    public AttachmentService(ChatAttachmentMapper attachments, FileObjectMapper files,
                             AidaProperties props) {
        this.attachments = attachments;
        this.files = files;
        this.props = props;
    }

    /** 发送请求里的一条附件（api 层的 record 映射到它，service 不依赖 api）。 */
    public record Input(String fileId, String kind, String caption) {
    }

    // ------------------------------------------------------------------ 上传完成

    /**
     * 上传完成 → 建 DRAFT 行。
     *
     * <p>非 CHAT 用途、未知类型直接忽略：知识库文档有自己的生命周期，
     * 不该在附件表里留一条永远发不出去的草稿。</p>
     */
    @EventListener
    public void onFileCompleted(FileCompletedEvent event) {
        if (event == null || !PURPOSE_CHAT.equalsIgnoreCase(event.purpose())) {
            return;
        }
        AttachmentKind kind = AttachmentKind.fromExtension(event.extension());
        if (kind == null) {
            return;
        }
        ChatAttachmentEntity row = new ChatAttachmentEntity();
        row.setId(Ulid.next());
        row.setMessageId(null);
        row.setFileId(event.fileId());
        row.setKind(kind.code());
        row.setName(event.name());
        row.setMime(event.mime());
        row.setSizeBytes(event.sizeBytes());
        row.setSortNo(0);
        row.setStatus(STATUS_DRAFT);
        row.setCreatedAt(now());
        row.setUpdatedAt(now());
        attachments.insert(row);
        log.info("聊天附件草稿：file={} kind={} size={}", event.fileId(), kind.code(), event.sizeBytes());
    }

    // ------------------------------------------------------------------ 绑定

    /**
     * 把附件绑到一条已落库的用户消息上。
     *
     * <p>校验顺序刻意从"便宜"到"贵"：数量 → 归属/状态 → 类型 → 大小。
     * 全部通过才写库，避免"一半绑定成功"的中间态。</p>
     */
    @Transactional
    public List<ChatAttachmentEntity> bind(String messageId, String userId, List<Input> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        int max = props.getChat().getMaxAttachments();
        if (inputs.size() > max) {
            throw new BizException(ErrorCode.ATTACHMENT_TOO_MANY,
                    "一条消息最多 " + max + " 个附件，当前 " + inputs.size() + " 个");
        }
        // 先做纯形状校验（数量/空 id/重复），再查库：
        // 请求本身有问题时不该先打一轮数据库，也不该出现"查到第三个才发现重复"
        Set<String> seen = new HashSet<>();
        for (Input input : inputs) {
            if (input == null || input.fileId() == null || input.fileId().isBlank()) {
                throw new BizException(ErrorCode.BAD_REQUEST, "附件缺少 fileId");
            }
            if (!seen.add(input.fileId())) {
                throw new BizException(ErrorCode.BAD_REQUEST,
                        "同一条消息里重复引用了同一个文件：" + input.fileId());
            }
        }
        List<ChatAttachmentEntity> rows = new ArrayList<>(inputs.size());
        int sortNo = 0;
        for (Input input : inputs) {
            FileObjectEntity file = files.selectById(input.fileId());
            if (file == null || (userId != null && !userId.isBlank() && !userId.equals(file.getUserId()))) {
                // 不区分"不存在"与"不是你的"：多用户阶段不该泄露别人文件是否存在
                throw new BizException(ErrorCode.FILE_NOT_FOUND, "附件不存在或无权访问：" + input.fileId());
            }
            if (!"COMPLETE".equals(file.getStatus())) {
                throw new BizException(ErrorCode.ATTACHMENT_NOT_READY,
                        "附件尚未上传完成：" + file.getName() + "（" + file.getStatus() + "）");
            }
            if (file.getPurpose() != null && !PURPOSE_CHAT.equalsIgnoreCase(file.getPurpose())) {
                throw new BizException(ErrorCode.ATTACHMENT_TYPE_NOT_ALLOWED,
                        "该文件是按知识库用途上传的，不能作为聊天附件：" + file.getName());
            }
            AttachmentKind kind = AttachmentKind.fromExtension(extension(file.getName()));
            if (kind == null) {
                throw new BizException(ErrorCode.ATTACHMENT_TYPE_NOT_ALLOWED,
                        "聊天只支持图片 / PDF / Word / Excel：" + file.getName());
            }
            String declared = input.kind() == null ? "" : input.kind().trim();
            if (!declared.isEmpty() && AttachmentKind.fromCode(declared) != kind) {
                // 前端声明的类型与扩展名不一致：以后缀为准，但要让前端知道自己的判断错了
                throw new BizException(ErrorCode.ATTACHMENT_TYPE_NOT_ALLOWED,
                        "附件类型与文件不一致：" + file.getName() + " 是 " + kind.code() + "，请求里写的是 " + declared);
            }
            long size = file.getSizeBytes() == null ? 0 : file.getSizeBytes();
            long limit = kind.isImage()
                    ? props.getChat().getImageMaxBytes() : props.getChat().getDocumentMaxBytes();
            if (size > limit) {
                throw new BizException(ErrorCode.ATTACHMENT_TOO_LARGE,
                        (kind.isImage() ? "图片" : "文档") + "上限 " + mb(limit) + "MB，"
                                + file.getName() + " 有 " + mb(size) + "MB");
            }

            ChatAttachmentEntity row = findDraft(file.getId());
            boolean existing = row != null;
            if (!existing) {
                // DRAFT 可能因为事件丢失/旧数据不存在：这里补一条 BOUND，不阻断发送
                row = new ChatAttachmentEntity();
                row.setId(Ulid.next());
                row.setFileId(file.getId());
                row.setKind(kind.code());
                row.setName(file.getName());
                row.setMime(file.getMime());
                row.setSizeBytes(size);
                row.setCreatedAt(now());
            }
            row.setMessageId(messageId);
            row.setCaption(trimCaption(input.caption()));
            row.setSortNo(sortNo);
            row.setStatus(STATUS_BOUND);
            row.setUpdatedAt(now());
            if (existing) {
                attachments.updateById(row);
            } else {
                attachments.insert(row);
            }
            rows.add(row);
            sortNo++;
        }
        log.info("附件已绑定：message={} 数量={} kinds={}", messageId, rows.size(),
                rows.stream().map(ChatAttachmentEntity::getKind).toList());
        return rows;
    }

    // ------------------------------------------------------------------ 读

    /** 批量取附件（历史消息用），一次查询，避免每条消息一次 SQL。 */
    public Map<String, List<ChatAttachmentEntity>> byMessageIds(Collection<String> messageIds) {
        Map<String, List<ChatAttachmentEntity>> grouped = new HashMap<>();
        if (messageIds == null || messageIds.isEmpty()) {
            return grouped;
        }
        List<ChatAttachmentEntity> rows = attachments.selectList(
                Wrappers.<ChatAttachmentEntity>lambdaQuery()
                        .in(ChatAttachmentEntity::getMessageId, messageIds)
                        .orderByAsc(ChatAttachmentEntity::getSortNo));
        for (ChatAttachmentEntity row : rows) {
            grouped.computeIfAbsent(row.getMessageId(), key -> new ArrayList<>()).add(row);
        }
        return grouped;
    }

    public List<ChatAttachmentEntity> byMessageId(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return List.of();
        }
        return attachments.selectList(Wrappers.<ChatAttachmentEntity>lambdaQuery()
                .eq(ChatAttachmentEntity::getMessageId, messageId)
                .orderByAsc(ChatAttachmentEntity::getSortNo));
    }

    /**
     * 历史消息里的占位符（P1）。
     *
     * <p>历史里不再重发图片数据：一张 1.5MB 的图转 base64 就是 200 万字符，
     * 每轮都带等于把上下文直接烧穿。图片给 {@code [图片: 名称]}，
     * 文档给 {@code [文档: 名称]}，caption 非空时拼在后面。</p>
     */
    public String placeholderText(List<ChatAttachmentEntity> rows) {
        if (rows == null || rows.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (ChatAttachmentEntity row : rows) {
            if (builder.length() > 0) {
                builder.append('\n');
            }
            boolean image = AttachmentKind.fromCode(row.getKind()) == AttachmentKind.IMAGE;
            builder.append('[').append(image ? "图片" : "文档").append(": ").append(row.getName());
            if (row.getCaption() != null && !row.getCaption().isBlank()) {
                builder.append(" — ").append(row.getCaption().trim());
            }
            builder.append(']');
        }
        return builder.toString();
    }

    /** 会话标题兜底：用户只发了附件、没写字时，用第一个附件的文件名当标题。 */
    public String titleHint(List<ChatAttachmentEntity> rows) {
        return rows == null || rows.isEmpty() ? null : rows.get(0).getName();
    }

    private ChatAttachmentEntity findDraft(String fileId) {
        return attachments.selectOne(Wrappers.<ChatAttachmentEntity>lambdaQuery()
                .eq(ChatAttachmentEntity::getFileId, fileId)
                .eq(ChatAttachmentEntity::getStatus, STATUS_DRAFT)
                .orderByDesc(ChatAttachmentEntity::getCreatedAt)
                .last("LIMIT 1"));
    }

    private static String extension(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String trimCaption(String caption) {
        if (caption == null) {
            return null;
        }
        String value = caption.trim();
        return value.isEmpty() ? null : (value.length() > 500 ? value.substring(0, 500) : value);
    }

    private static long mb(long bytes) {
        return Math.max(1, Math.round(bytes / (1024.0 * 1024.0)));
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
