package com.aida.knowledge.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.event.FileCompletedEvent;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.config.AidaProperties;
import com.aida.knowledge.api.dto.FileDtos;
import com.aida.knowledge.domain.FileSignature;
import com.aida.knowledge.storage.FileStorage;
import com.aida.knowledge.store.FileObjectEntity;
import com.aida.knowledge.store.FileObjectMapper;
import com.aida.taskbus.TaskBus;
import com.aida.taskbus.TaskTopics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 上传编排（SPEC §12.1）。
 *
 * <pre>
 * POST /files/presign -> 校验 + 生成 objectKey + 建分片上传 + 签名每一片
 * PUT  分片           -> MinIO 直传（本地模式走后端）
 * POST /files/complete-> 合并 + 校验大小 + 落 file_object + 建 kb_document + 投 kb.ingest
 * </pre>
 *
 * <p>为什么"合并"必须由后端做：前端只回传 ETag，片数、大小、是否缺片都在服务端
 * 再校验一遍。信任前端的"我传完了"，等于让世界上任何一个浏览器决定库里有什么。</p>
 */
@Service
public class FileService {

    private static final Logger log = LoggerFactory.getLogger(FileService.class);

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    /** 上传用途（V6）：知识库 / 聊天附件。 */
    public static final String PURPOSE_KB = "KB";
    public static final String PURPOSE_CHAT = "CHAT";

    private final FileStorage storage;
    private final FileObjectMapper files;
    private final com.aida.knowledge.store.KbDocumentMapper documents;
    private final SoftDeleteService softDelete;
    private final AidaProperties props;
    private final TaskBus bus;
    private final org.springframework.context.ApplicationEventPublisher events;

    public FileService(FileStorage storage, FileObjectMapper files,
                       com.aida.knowledge.store.KbDocumentMapper documents,
                       SoftDeleteService softDelete, AidaProperties props, TaskBus bus,
                       org.springframework.context.ApplicationEventPublisher events) {
        this.storage = storage;
        this.files = files;
        this.documents = documents;
        this.softDelete = softDelete;
        this.props = props;
        this.bus = bus;
        this.events = events;
    }

    // ------------------------------------------------------------------ presign

    @Transactional
    public FileDtos.PresignResponse presign(String userId, FileDtos.PresignRequest request) {
        String name = safeName(request.name());
        String extension = extension(name);
        String purpose = normalizePurpose(request.purpose());
        boolean chat = PURPOSE_CHAT.equals(purpose);
        String allow = chat ? props.getUpload().getChatAllowTypes() : props.getUpload().getAllowTypes();
        if (!allowed(extension, allow)) {
            throw new BizException(chat ? ErrorCode.ATTACHMENT_TYPE_NOT_ALLOWED : ErrorCode.KB_TYPE_NOT_ALLOWED,
                    "不支持的文件类型：" + (extension.isBlank() ? "未知" : extension)
                            + "（允许：" + allow + "）");
        }
        long size = request.size();
        if (size <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件大小必须大于 0");
        }
        long maxSize = chat ? chatLimit(extension) : props.getUpload().getMaxSizeBytes();
        if (size > maxSize) {
            throw new BizException(chat ? ErrorCode.ATTACHMENT_TOO_LARGE : ErrorCode.KB_TOO_LARGE,
                    (chat ? "聊天附件超过上限 " : "文件超过上限 ") + maxSize + " 字节");
        }
        int partSize = Math.max(5 * 1024 * 1024, props.getUpload().getPartSizeBytes());
        int totalParts = (int) ((size + partSize - 1) / partSize);
        if (totalParts > props.getUpload().getMaxParts()) {
            throw new BizException(ErrorCode.KB_TOO_LARGE, "分片数超过上限 " + props.getUpload().getMaxParts());
        }

        String fileId = Ulid.next();
        // objectKey 只由后端拼：{userId}/{yyyyMM}/{ulid}，前端没有任何入口改它
        String objectKey = safeUser(userId) + "/"
                + LocalDateTime.now(ZoneOffset.UTC).format(MONTH) + "/" + fileId;

        String uploadId = storage.beginUpload(objectKey, request.mime());
        FileObjectEntity row = new FileObjectEntity();
        row.setId(fileId);
        row.setUserId(userId);
        row.setObjectKey(objectKey);
        row.setName(name);
        row.setSizeBytes(size);
        row.setMime(blankToNull(request.mime()));
        row.setSha256(blankToNull(request.sha256()));
        row.setStorage(storage.mode());
        row.setUploadId(uploadId);
        row.setPartSize(partSize);
        row.setTotalParts(totalParts);
        row.setPurpose(purpose);
        row.setStatus("UPLOADING");
        row.setCreatedAt(now());
        row.setUpdatedAt(now());
        files.insert(row);

        List<FileDtos.PartTicket> tickets = new ArrayList<>(totalParts);
        for (int part = 1; part <= totalParts; part++) {
            String url = storage.presignPart(objectKey, uploadId, part);
            if (url == null) {
                // 本地模式：后端自己收片，路由形状与直传一致（PUT 一片）
                url = "/api/v1/files/" + fileId + "/parts/" + part;
            }
            tickets.add(new FileDtos.PartTicket(part, url));
        }
        log.info("上传已创建：file={} user={} name={} size={} parts={} mode={} purpose={}",
                fileId, userId, name, size, totalParts, storage.mode(), purpose);
        return new FileDtos.PresignResponse(fileId, objectKey, storage.mode(), partSize, totalParts, tickets);
    }

    // ------------------------------------------------------------------ 分片

    /** 续传入口：返回已收到的分片号，前端跳过它们。 */
    public FileDtos.UploadState state(String fileId, String userId) {
        FileObjectEntity row = require(fileId, userId);
        List<Integer> received = storage.receivedParts(row.getObjectKey(), row.getUploadId());
        return new FileDtos.UploadState(row.getId(), row.getStatus(),
                row.getPartSize() == null ? 0 : row.getPartSize(),
                row.getTotalParts() == null ? 0 : row.getTotalParts(),
                received);
    }

    /** 本地模式的分片接收（desktop）；MinIO 模式会拒绝，避免绕过直传。 */
    public void writePart(String fileId, int partNumber, String userId, InputStream body) {
        FileObjectEntity row = require(fileId, userId);
        if (partNumber < 1 || row.getTotalParts() == null || partNumber > row.getTotalParts()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "分片序号越界：" + partNumber);
        }
        storage.writePart(row.getObjectKey(), partNumber, body);
    }

    // ------------------------------------------------------------------ complete

    @Transactional
    public FileDtos.CompleteResponse complete(String fileId, String userId, List<FileDtos.CompletePart> parts) {
        FileObjectEntity row = require(fileId, userId);
        if (!"UPLOADING".equals(row.getStatus())) {
            throw new BizException(ErrorCode.KB_STATUS_INVALID, "该上传已结束：" + row.getStatus());
        }
        int total = row.getTotalParts() == null ? 0 : row.getTotalParts();
        List<FileStorage.Part> merged = normalizeParts(parts, total);

        storage.completeUpload(row.getObjectKey(), row.getUploadId(), merged);
        long actual = storage.sizeOf(row.getObjectKey());
        if (actual < 0) {
            row.setStatus("ABORTED");
            row.setUpdatedAt(now());
            files.updateById(row);
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "合并后找不到对象");
        }
        long declared = row.getSizeBytes() == null ? 0 : row.getSizeBytes();
        if (actual != declared) {
            // 大小对不上：删掉半成品，让用户重传，避免"库里有文件、内容是残缺的"
            storage.delete(row.getObjectKey());
            row.setStatus("ABORTED");
            row.setUpdatedAt(now());
            files.updateById(row);
            throw new BizException(ErrorCode.FILE_UPLOAD_INCOMPLETE,
                    "分片合并后大小不一致：声明 " + declared + "，实际 " + actual);
        }

        row.setStatus("COMPLETE");
        row.setUpdatedAt(now());
        files.updateById(row);

        if (PURPOSE_CHAT.equals(purposeOf(row))) {
            // 聊天附件：校验真实类型 → 建 DRAFT（chat 侧监听事件）→ 不进解析流水线。
            // 顺序是"先校验再标记完成"之外的实现细节：complete 里已经标记了 COMPLETE，
            // 所以校验失败要把状态改回去，否则库里会留一份"完成但不可用"的文件。
            try {
                verifySignature(row);
            } catch (RuntimeException ex) {
                row.setStatus("ABORTED");
                row.setUpdatedAt(now());
                files.updateById(row);
                storage.delete(row.getObjectKey());
                throw ex;
            }
            events.publishEvent(new FileCompletedEvent(row.getId(), row.getUserId(), PURPOSE_CHAT,
                    row.getName(), row.getMime(), actual, extension(row.getName())));
            log.info("聊天附件上传完成：file={} name={} size={}", fileId, row.getName(), actual);
            return new FileDtos.CompleteResponse(fileId, null, actual, "READY");
        }

        String documentId = createDocument(row);
        bus.publish(TaskTopics.KB_INGEST, "kb:" + documentId, Map.of("documentId", documentId));
        log.info("上传完成并投递解析：file={} doc={} size={}", fileId, documentId, actual);
        return new FileDtos.CompleteResponse(fileId, documentId, actual, "PENDING");
    }

    /** 聊天附件的真实类型校验：头 16 字节必须与扩展名相符（见 {@link FileSignature}）。 */
    private void verifySignature(FileObjectEntity row) {
        String extension = extension(row.getName());
        byte[] head = storage.readHead(row.getObjectKey(), 16);
        if (head.length == 0) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "无法读取文件内容：" + row.getName());
        }
        if (!FileSignature.matches(extension, head)) {
            throw new BizException(ErrorCode.ATTACHMENT_TYPE_NOT_ALLOWED,
                    "文件内容与扩展名不符（" + extension + "）：" + row.getName());
        }
    }

    private List<FileStorage.Part> normalizeParts(List<FileDtos.CompletePart> parts, int total) {
        if (parts == null || parts.isEmpty()) {
            throw new BizException(ErrorCode.FILE_UPLOAD_INCOMPLETE, "缺少分片清单");
        }
        Set<Integer> seen = new HashSet<>();
        List<FileStorage.Part> merged = new ArrayList<>(parts.size());
        for (FileDtos.CompletePart part : parts) {
            if (part == null || part.partNumber() < 1 || part.partNumber() > total) {
                throw new BizException(ErrorCode.BAD_REQUEST, "分片序号越界");
            }
            if (!seen.add(part.partNumber())) {
                throw new BizException(ErrorCode.BAD_REQUEST, "分片重复：" + part.partNumber());
            }
            merged.add(new FileStorage.Part(part.partNumber(), part.etag()));
        }
        merged.sort((a, b) -> Integer.compare(a.partNumber(), b.partNumber()));
        if (merged.size() != total) {
            List<Integer> missing = new ArrayList<>();
            for (int part = 1; part <= total; part++) {
                if (!seen.contains(part)) {
                    missing.add(part);
                }
            }
            throw new BizException(ErrorCode.FILE_UPLOAD_INCOMPLETE,
                    "分片不完整：应有 " + total + " 片，收到 " + merged.size()
                            + (missing.isEmpty() ? "" : "，缺少 " + missing.subList(0, Math.min(5, missing.size()))));
        }
        return merged;
    }

    private String createDocument(FileObjectEntity file) {
        String documentId = Ulid.next();
        com.aida.knowledge.store.KbDocumentEntity doc = new com.aida.knowledge.store.KbDocumentEntity();
        doc.setId(documentId);
        doc.setUserId(file.getUserId());
        doc.setFileId(file.getId());
        doc.setName(file.getName());
        doc.setMime(file.getMime());
        doc.setSizeBytes(file.getSizeBytes());
        doc.setSource("UPLOAD");
        doc.setStatus(com.aida.knowledge.domain.DocumentStatus.PENDING);
        doc.setChunkCount(0);
        doc.setTokenCount(0);
        doc.setDim(0);
        doc.setCreatedAt(now());
        doc.setUpdatedAt(now());
        documents.insert(doc);
        return documentId;
    }

    // ------------------------------------------------------------------ 下载 / 删除

    /**
     * 取文件字节用于内部读取（agent 解析/内联用）。
     *
     * <p>返回的 {@code temporary} 表示"这是为本次读取物化的副本"：本地存储模式
     * 直接返回原文件（不复制 20MB），MinIO 模式下载到临时目录，调用方用完要删。</p>
     */
    public record ContentSource(Path path, boolean temporary) {
    }

    public ContentSource openContent(String fileId, String userId) {
        if (userId == null || userId.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "内部读取文件必须带 userId");
        }
        FileObjectEntity row = require(fileId, userId);
        if (!"COMPLETE".equals(row.getStatus())) {
            throw new BizException(ErrorCode.KB_STATUS_INVALID, "文件尚未上传完成：" + row.getStatus());
        }
        Path temp = tempDir().resolve(row.getId() + suffix(row.getName()));
        Path path = storage.materialize(row.getObjectKey(), temp);
        return new ContentSource(path, path.equals(temp));
    }

    /** 临时下载地址；本地模式返回 null，由 Controller 流式下发。 */
    public String downloadUrl(String fileId, String userId) {
        FileObjectEntity row = require(fileId, userId);
        return storage.presignedDownloadUrl(row.getObjectKey(), row.getName(),
                props.getUpload().getPresignTtlSec());
    }

    public Path localPath(String fileId, String userId) {
        FileObjectEntity row = require(fileId, userId);
        if (!"LOCAL".equals(row.getStorage())) {
            throw new BizException(ErrorCode.BAD_REQUEST, "该文件不在本地存储");
        }
        return ((com.aida.knowledge.storage.LocalFileStorage) storage).pathOf(row.getObjectKey());
    }

    @Transactional
    public void delete(String fileId, String userId, String operator) {
        FileObjectEntity row = require(fileId, userId);
        softDelete.markDeleted(SoftDeleteTable.FILE_OBJECT, row.getId(), operator);
        storage.delete(row.getObjectKey());
    }

    public FileObjectEntity require(String fileId, String userId) {
        FileObjectEntity row = files.selectById(fileId);
        if (row == null) {
            throw new BizException(ErrorCode.FILE_NOT_FOUND);
        }
        if (userId != null && !userId.isBlank() && !userId.equals(row.getUserId())) {
            // 不区分"不存在"和"不是你的"：多用户阶段不该泄露别人的文件是否存在
            throw new BizException(ErrorCode.FILE_NOT_FOUND);
        }
        return row;
    }

    // ------------------------------------------------------------------ 辅助

    private boolean allowed(String extension, String allow) {
        if (allow == null || allow.isBlank()) {
            // 留空 = 不限制（M3 的行为）：这是"配置没填"而不是"什么都不许传"
            return true;
        }
        for (String item : allow.split(",")) {
            if (item.trim().equalsIgnoreCase(extension)) {
                return true;
            }
        }
        return false;
    }

    /** 聊天附件按类型给不同上限：图片要内联进提示，文档要被解析，成本不同。 */
    private long chatLimit(String extension) {
        return switch (extension) {
            case "png", "jpg", "jpeg", "webp" -> props.getChat().getImageMaxBytes();
            default -> props.getChat().getDocumentMaxBytes();
        };
    }

    private static String normalizePurpose(String raw) {
        if (raw == null || raw.isBlank()) {
            return PURPOSE_KB;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if (!PURPOSE_KB.equals(value) && !PURPOSE_CHAT.equals(value)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "未知的上传用途：" + raw + "（KB / CHAT）");
        }
        return value;
    }

    /** V5 的历史行没有 purpose：一律当知识库文档，保持 M3 行为不变。 */
    private static String purposeOf(FileObjectEntity row) {
        return row.getPurpose() == null || row.getPurpose().isBlank() ? PURPOSE_KB : row.getPurpose();
    }

    private Path tempDir() {
        String configured = props.getKnowledge().getTempDir();
        Path dir = configured == null || configured.isBlank()
                ? Path.of(props.getDataDir() == null || props.getDataDir().isBlank()
                ? System.getProperty("user.home") + "/.aida" : props.getDataDir())
                .resolve("tmp").resolve("chat")
                : Path.of(configured).resolve("chat");
        try {
            Files.createDirectories(dir);
        } catch (IOException ex) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "无法创建临时目录：" + ex.getMessage());
        }
        return dir;
    }

    private static String suffix(String name) {
        String extension = extension(name == null ? "" : name);
        return extension.isEmpty() ? "" : "." + extension;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String safeName(String raw) {
        String name = raw == null ? "" : raw.trim().replace("\\", "/");
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件名不能为空");
        }
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

    /** objectKey 里的 userId 段只保留可安全出现在 URL/路径里的字符。 */
    private static String safeUser(String userId) {
        String value = userId == null || userId.isBlank() ? "anonymous" : userId;
        String safe = value.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.length() > 64 ? safe.substring(0, 64) : safe;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }
}
