package com.aida.knowledge.storage;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 本地盘实现（desktop profile）。
 *
 * <pre>
 * {data-dir}/files/{objectKey}                 最终文件
 * {data-dir}/upload/{objectKey}/part-00001     分片（合并后删除）
 * </pre>
 *
 * <p>分片文件按序号命名，所以"已收到哪些片"不需要额外索引文件——目录列表就是
 * 续传点。少一个索引就少一种"索引与数据不一致"的故障。</p>
 */
public class LocalFileStorage implements FileStorage {

    private static final Logger log = LoggerFactory.getLogger(LocalFileStorage.class);

    private final Path filesDir;
    private final Path uploadDir;

    public LocalFileStorage(AidaProperties props) {
        Path base = Path.of(props.getDataDir() == null || props.getDataDir().isBlank()
                ? System.getProperty("user.home") + "/.aida" : props.getDataDir());
        this.filesDir = base.resolve("files");
        this.uploadDir = base.resolve("upload");
        try {
            Files.createDirectories(filesDir);
            Files.createDirectories(uploadDir);
        } catch (IOException ex) {
            throw new IllegalStateException("无法创建本地文件目录：" + ex.getMessage(), ex);
        }
    }

    @Override
    public String mode() {
        return "LOCAL";
    }

    @Override
    public String beginUpload(String objectKey, String mime) {
        try {
            Files.createDirectories(uploadDir.resolve(safe(objectKey)));
        } catch (IOException ex) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "创建上传目录失败：" + ex.getMessage());
        }
        return "local";
    }

    @Override
    public String presignPart(String objectKey, String uploadId, int partNumber) {
        // 本地模式没有"直传存储"这回事，由后端接收（路由见 FileController）
        return null;
    }

    @Override
    public List<Integer> receivedParts(String objectKey, String uploadId) {
        Path dir = uploadDir.resolve(safe(objectKey));
        List<Integer> parts = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return parts;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(path -> {
                Integer number = partNumber(path.getFileName().toString());
                if (number != null) {
                    parts.add(number);
                }
            });
        } catch (IOException ex) {
            log.warn("列出本地分片失败：key={} err={}", objectKey, ex.toString());
        }
        parts.sort(Comparator.naturalOrder());
        return parts;
    }

    @Override
    public void completeUpload(String objectKey, String uploadId, List<Part> parts) {
        Path dir = uploadDir.resolve(safe(objectKey));
        Path target = filesDir.resolve(safe(objectKey));
        try {
            Files.createDirectories(target.getParent());
            try (OutputStream out = Files.newOutputStream(target)) {
                int expected = 1;
                for (Part part : parts) {
                    if (part.partNumber() != expected) {
                        throw new BizException(ErrorCode.FILE_UPLOAD_INCOMPLETE,
                                "分片序号不连续：期望 " + expected + "，收到 " + part.partNumber());
                    }
                    Path source = dir.resolve(partName(part.partNumber()));
                    if (!Files.isRegularFile(source)) {
                        throw new BizException(ErrorCode.FILE_UPLOAD_INCOMPLETE,
                                "缺少分片 " + part.partNumber());
                    }
                    Files.copy(source, out);
                    expected++;
                }
            }
            // 分片是临时文件，不是业务数据：合并完成后清理，符合软删约定
            deleteDir(dir);
        } catch (BizException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "合并分片失败：" + ex.getMessage());
        }
    }

    @Override
    public long sizeOf(String objectKey) {
        Path target = filesDir.resolve(safe(objectKey));
        try {
            return Files.isRegularFile(target) ? Files.size(target) : -1;
        } catch (IOException ex) {
            return -1;
        }
    }

    @Override
    public byte[] readHead(String objectKey, int maxBytes) {
        Path target = filesDir.resolve(safe(objectKey));
        if (!Files.isRegularFile(target) || maxBytes <= 0) {
            return new byte[0];
        }
        try (InputStream in = Files.newInputStream(target)) {
            return in.readNBytes(maxBytes);
        } catch (IOException ex) {
            log.warn("读取文件头失败：key={} err={}", objectKey, ex.toString());
            return new byte[0];
        }
    }

    @Override
    public String presignedDownloadUrl(String objectKey, String fileName, int ttlSec) {
        // 本地模式由后端流式下发，URL 指向后端自己的下载接口（FileService 负责拼接）
        return null;
    }

    @Override
    public Path materialize(String objectKey, Path target) {
        Path source = filesDir.resolve(safe(objectKey));
        if (!Files.isRegularFile(source)) {
            throw new BizException(ErrorCode.FILE_NOT_FOUND, "对象不存在：" + objectKey);
        }
        // 本地模式就是"文件已经在这台机器上"：直接返回原路径，不复制 500MB。
        // 调用方据此判断不需要删除临时文件（见 DocumentIngestHandler）。
        return source;
    }

    @Override
    public void writePart(String objectKey, int partNumber, InputStream body) {
        Path dir = uploadDir.resolve(safe(objectKey));
        try {
            Files.createDirectories(dir);
            Path target = dir.resolve(partName(partNumber));
            Files.copy(body, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "写入分片失败：" + ex.getMessage());
        }
    }

    @Override
    public void delete(String objectKey) {
        try {
            Files.deleteIfExists(filesDir.resolve(safe(objectKey)));
        } catch (IOException ex) {
            log.warn("删除本地文件失败：key={} err={}", objectKey, ex.toString());
        }
    }

    /** 读取最终文件（下载接口用）。 */
    public Path pathOf(String objectKey) {
        return filesDir.resolve(safe(objectKey));
    }

    private static String partName(int partNumber) {
        return String.format("part-%05d", partNumber);
    }

    private static Integer partNumber(String name) {
        if (!name.startsWith("part-")) {
            return null;
        }
        try {
            return Integer.parseInt(name.substring(5));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** objectKey 由后端生成（user/yyyyMM/ulid），这里再挡一次目录穿越。 */
    private static String safe(String objectKey) {
        if (objectKey == null || objectKey.contains("..") || objectKey.startsWith("/")
                || objectKey.contains("\\")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "非法的对象键");
        }
        return objectKey;
    }

    private static void deleteDir(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path path : stream.toList()) {
                Files.deleteIfExists(path);
            }
        }
        Files.deleteIfExists(dir);
    }
}
