package com.aida.knowledge.storage;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;

/**
 * 文件存储抽象（SPEC §12.1）：dev 走 MinIO 分片直传，desktop 走本地盘。
 *
 * <p>接口刻意只描述"分片上传"这一件事，不暴露 bucket / key 之外的存储概念：
 * 上层（{@code FileService}）不需要知道自己面对的是 S3 还是磁盘，
 * 前端更是完全一样——这正是"desktop 接口不变"的落地方式。</p>
 */
public interface FileStorage {

    /** MINIO / LOCAL，落库用。 */
    String mode();

    /** 发起一次分片上传，返回存储侧句柄（本地模式返回固定的 "local"）。 */
    String beginUpload(String objectKey, String mime);

    /**
     * 给第 {@code partNumber} 片签一个直传 URL。
     *
     * @return null 表示"由后端自己接收分片"（本地模式），调用方据此改用
     *         {@code /files/{id}/parts/{n}} 路由
     */
    String presignPart(String objectKey, String uploadId, int partNumber);

    /** 已收到的分片号（升序）；续传时前端据此跳过已传部分。 */
    List<Integer> receivedParts(String objectKey, String uploadId);

    /** 合并分片。本地模式下 etag 可为空。 */
    void completeUpload(String objectKey, String uploadId, List<Part> parts);

    /** 对象实际大小（字节）；不存在返回 -1。 */
    long sizeOf(String objectKey);

    /**
     * 只读对象的前 {@code maxBytes} 字节（魔数校验用）。
     *
     * <p>为什么不让上层 {@code materialize} 再读：一个 20MB 的 xlsx 只为了看
     * 前 4 个字节就完整下载一遍，既慢又占磁盘。MinIO 走 Range 请求，本地盘走
     * 普通输入流——语义一致，代价差两个数量级。</p>
     *
     * @return 实际读到的字节（可能少于 {@code maxBytes}）；对象不存在返回空数组
     */
    byte[] readHead(String objectKey, int maxBytes);

    /** 临时下载 URL（默认有效期由调用方给）。 */
    String presignedDownloadUrl(String objectKey, String fileName, int ttlSec);

    /** 把对象落到本地文件（解析流水线用）；返回落盘路径。 */
    Path materialize(String objectKey, Path target);

    /** 直接写入一片（仅本地模式支持）。 */
    void writePart(String objectKey, int partNumber, InputStream body);

    void delete(String objectKey);

    record Part(int partNumber, String etag) {
    }
}
