package com.aida.knowledge.storage;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;

/**
 * 存储没配好时的占位实现（M3 加固）。
 *
 * <p>为什么不让后端启动失败：上传是**可选能力**，聊天、计划、检索、记忆都不依赖它。
 * 一个环境变量少写个 `http://` 就让整个应用起不来，是把"可选项"当成了"必需品"。</p>
 *
 * <p>但也不能静默：所有方法都抛 {@code FILE_STORAGE_ERROR}，接口返回明确原因，
 * 前端会把它显示成"上传失败：对象存储未就绪…"，启动日志里还有一条 ERROR。
 * "能跑但一上传就报错，且报错说得清" 比 "整个后端起不来" 更接近可用。</p>
 */
public class UnavailableFileStorage implements FileStorage {

    private final String reason;

    public UnavailableFileStorage(String reason) {
        this.reason = reason;
    }

    @Override
    public String mode() {
        return "UNAVAILABLE";
    }

    @Override
    public String beginUpload(String objectKey, String mime) {
        throw unavailable();
    }

    @Override
    public String presignPart(String objectKey, String uploadId, int partNumber) {
        throw unavailable();
    }

    @Override
    public List<Integer> receivedParts(String objectKey, String uploadId) {
        throw unavailable();
    }

    @Override
    public void completeUpload(String objectKey, String uploadId, List<Part> parts) {
        throw unavailable();
    }

    @Override
    public long sizeOf(String objectKey) {
        return -1;
    }

    @Override
    public byte[] readHead(String objectKey, int maxBytes) {
        throw unavailable();
    }

    @Override
    public String presignedDownloadUrl(String objectKey, String fileName, int ttlSec) {
        throw unavailable();
    }

    @Override
    public Path materialize(String objectKey, Path target) {
        throw unavailable();
    }

    @Override
    public void writePart(String objectKey, int partNumber, InputStream body) {
        throw unavailable();
    }

    @Override
    public void delete(String objectKey) {
        // 删是幂等清理：存储都不可用时没必要让它失败
    }

    private BizException unavailable() {
        return new BizException(ErrorCode.FILE_STORAGE_ERROR,
                "对象存储未就绪，上传/下载不可用：" + reason);
    }
}
