package com.aida.knowledge.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.Ulid;
import com.aida.common.softdelete.SoftDeleteService;
import com.aida.common.softdelete.SoftDeleteTable;
import com.aida.config.AidaProperties;
import com.aida.knowledge.api.dto.FileDtos;
import com.aida.knowledge.storage.FileStorage;
import com.aida.knowledge.store.FileObjectEntity;
import com.aida.knowledge.store.FileObjectMapper;
import com.aida.taskbus.TaskBus;
import com.aida.taskbus.TaskTopics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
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

    private final FileStorage storage;
    private final FileObjectMapper files;
    private final com.aida.knowledge.store.KbDocumentMapper documents;
    private final SoftDeleteService softDelete;
    private final AidaProperties props;
    private final TaskBus bus;

    public FileService(FileStorage storage, FileObjectMapper files,
                       com.aida.knowledge.store.KbDocumentMapper documents,
                       SoftDeleteService softDelete, AidaProperties props, TaskBus bus) {
        this.storage = storage;
        this.files = files;
        this.documents = documents;
        this.softDelete = softDelete;
        this.props = props;
        this.bus = bus;
    }

    // ------------------------------------------------------------------ presign

    @Transactional
    public FileDtos.PresignResponse presign(String userId, FileDtos.PresignRequest request) {
        String name = safeName(request.name());
        String extension = extension(name);
        if (!allowed(extension)) {
            throw new BizException(ErrorCode.KB_TYPE_NOT_ALLOWED,
                    "不支持的文件类型：" + (extension.isBlank() ? "未知" : extension)
                            + "（允许：" + props.getUpload().getAllowTypes() + "）");
        }
        long size = request.size();
        if (size <= 0) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件大小必须大于 0");
        }
        if (size > props.getUpload().getMaxSizeBytes()) {
            throw new BizException(ErrorCode.KB_TOO_LARGE,
                    "文件超过上限 " + props.getUpload().getMaxSizeBytes() + " 字节");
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
        log.info("上传已创建：file={} user={} name={} size={} parts={} mode={}",
                fileId, userId, name, size, totalParts, storage.mode());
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

        String documentId = createDocument(row);
        bus.publish(TaskTopics.KB_INGEST, "kb:" + documentId, Map.of("documentId", documentId));
        log.info("上传完成并投递解析：file={} doc={} size={}", fileId, documentId, actual);
        return new FileDtos.CompleteResponse(fileId, documentId, actual, "PENDING");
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

    private boolean allowed(String extension) {
        String allow = props.getUpload().getAllowTypes();
        if (allow == null || allow.isBlank()) {
            return true;
        }
        for (String item : allow.split(",")) {
            if (item.trim().equalsIgnoreCase(extension)) {
                return true;
            }
        }
        return false;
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
