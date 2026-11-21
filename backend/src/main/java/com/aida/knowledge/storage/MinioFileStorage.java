package com.aida.knowledge.storage;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * MinIO / S3 兼容实现（dev、server profile）。
 *
 * <p>三个关键点：</p>
 * <ol>
 *   <li><b>path-style</b>：MinIO 默认不支持 virtual-host 风格（bucket.endpoint），
 *       不打开这个开关，预签名 URL 的 host 会变成 {@code aida-files.127.0.0.1}，浏览器直接解析失败；</li>
 *   <li><b>分片预签名</b>：只有 AWS SDK 的 {@code presignUploadPart} 能给 UploadPart 单独签名，
 *       MinIO 自家 SDK 只能给整个对象签；</li>
 *   <li><b>CompleteMultipartUpload 由后端做</b>：frontend 只回传 ETag，
 *       合并动作留在服务端，才能校验"片数/大小/摘要"之后再落库。</li>
 * </ol>
 */
public class MinioFileStorage implements FileStorage {

    private static final Logger log = LoggerFactory.getLogger(MinioFileStorage.class);

    private final AidaProperties props;
    private final S3Client client;
    private final S3Presigner presigner;
    private final String bucket;

    public MinioFileStorage(AidaProperties props) {
        this.props = props;
        AidaProperties.Upload.Minio minio = props.getUpload().getMinio();
        if (isBlank(minio.getAccessKey()) || isBlank(minio.getSecretKey())) {
            throw new IllegalStateException(
                    "upload.mode=minio 但缺少 AIDA_MINIO_ACCESS_KEY / AIDA_MINIO_SECRET_KEY");
        }
        this.bucket = isBlank(minio.getBucket()) ? "aida-files" : minio.getBucket();
        StaticCredentialsProvider credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(minio.getAccessKey(), minio.getSecretKey()));
        Region region = Region.of(isBlank(minio.getRegion()) ? "us-east-1" : minio.getRegion());
        S3Configuration configuration = S3Configuration.builder().pathStyleAccessEnabled(true).build();
        // 必须显式校验 scheme：URI.create("127.0.0.1:9000") 不报错，
        // 但 AWS SDK 会在 endpointOverride 里抛 "URI scheme ... must not be null"，
        // 堆栈一路向上，看起来像"启动失败"，实际只是配置写法少了个 http://
        URI endpoint = parseEndpoint(minio.getEndpoint());

        this.client = S3Client.builder()
                .endpointOverride(endpoint)
                .credentialsProvider(credentials)
                .region(region)
                .serviceConfiguration(configuration)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
        this.presigner = S3Presigner.builder()
                .endpointOverride(endpoint)
                .credentialsProvider(credentials)
                .region(region)
                .serviceConfiguration(configuration)
                .build();
    }

    /** 解析并校验 endpoint：必须是带 host 的 http/https 绝对地址。 */
    private static URI parseEndpoint(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            throw new IllegalStateException("缺少 AIDA_MINIO_ENDPOINT（形如 http://127.0.0.1:9000）");
        }
        if (value.startsWith("CHANGE_ME")) {
            throw new IllegalStateException(
                    "AIDA_MINIO_ENDPOINT 还是占位符，请填真实地址（形如 http://127.0.0.1:9000）");
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException ex) {
            // 典型来源：127.0.0.1:9000（scheme 以数字开头，URI 直接判非法）
            throw new IllegalStateException(
                    "AIDA_MINIO_ENDPOINT 不是合法 URI：\"" + value + "\"，应形如 http://127.0.0.1:9000", ex);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new IllegalStateException(
                    "AIDA_MINIO_ENDPOINT 必须带协议：当前值 \"" + value + "\" 缺少 http:// 或 https://");
        }
        if (uri.getHost() == null) {
            throw new IllegalStateException(
                    "AIDA_MINIO_ENDPOINT 缺少主机名：当前值 \"" + value + "\"");
        }
        return uri;
    }

    @Override
    public String mode() {
        return "MINIO";
    }

    /** 启动时确保 bucket 存在；失败只告警，不阻止后端起（可能只是 MinIO 还没起来）。 */
    public void ensureBucket() {
        try {
            client.headBucket(builder -> builder.bucket(bucket));
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) {
                try {
                    client.createBucket(builder -> builder.bucket(bucket));
                    log.info("已创建对象存储 bucket：{}", bucket);
                } catch (S3Exception createEx) {
                    log.warn("创建 bucket 失败：{} err={}", bucket, createEx.getMessage());
                }
            } else {
                log.warn("检查 bucket 失败（继续运行）：{} err={}", bucket, ex.getMessage());
            }
        } catch (Exception ex) {
            log.warn("对象存储不可达（上传功能将不可用）：{}", ex.toString());
        }
    }

    @Override
    public String beginUpload(String objectKey, String mime) {
        try {
            CreateMultipartUploadResponse response = client.createMultipartUpload(builder -> {
                builder.bucket(bucket).key(objectKey);
                if (!isBlank(mime)) {
                    builder.contentType(mime);
                }
            });
            return response.uploadId();
        } catch (Exception ex) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "创建分片上传失败：" + ex.getMessage());
        }
    }

    @Override
    public String presignPart(String objectKey, String uploadId, int partNumber) {
        UploadPartRequest request = UploadPartRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .uploadId(uploadId)
                .partNumber(partNumber)
                .build();
        UploadPartPresignRequest presignRequest = UploadPartPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(Math.max(60, props.getUpload().getPresignTtlSec())))
                .uploadPartRequest(request)
                .build();
        return presigner.presignUploadPart(presignRequest).url().toString();
    }

    @Override
    public List<Integer> receivedParts(String objectKey, String uploadId) {
        List<Integer> parts = new ArrayList<>();
        try {
            ListPartsResponse response = client.listParts(builder ->
                    builder.bucket(bucket).key(objectKey).uploadId(uploadId));
            response.parts().forEach(part -> parts.add(part.partNumber()));
        } catch (Exception ex) {
            log.debug("列举已上传分片失败（按空处理）：key={} err={}", objectKey, ex.toString());
        }
        return parts;
    }

    @Override
    public void completeUpload(String objectKey, String uploadId, List<Part> parts) {
        try {
            // ETag 一律以存储侧 listParts 为准：浏览器读不到未暴露的 CORS 响应头，
            // 把"合并能不能成功"押在它上面是脆的；顺带还能挡住"声明传了其实没传"。
            Map<Integer, String> etags = new java.util.HashMap<>();
            ListPartsResponse listed = client.listParts(builder ->
                    builder.bucket(bucket).key(objectKey).uploadId(uploadId));
            listed.parts().forEach(part -> etags.put(part.partNumber(), part.eTag()));

            List<CompletedPart> completed = new ArrayList<>(parts.size());
            for (Part part : parts) {
                String etag = etags.get(part.partNumber());
                if (etag == null) {
                    throw new BizException(ErrorCode.FILE_UPLOAD_INCOMPLETE,
                            "存储侧缺少分片 " + part.partNumber());
                }
                completed.add(CompletedPart.builder()
                        .partNumber(part.partNumber())
                        .eTag(etag)
                        .build());
            }
            client.completeMultipartUpload(builder -> builder
                    .bucket(bucket)
                    .key(objectKey)
                    .uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(completed).build()));
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "合并分片失败：" + ex.getMessage());
        }
    }

    @Override
    public long sizeOf(String objectKey) {
        try {
            return client.headObject(builder -> builder.bucket(bucket).key(objectKey)).contentLength();
        } catch (NoSuchKeyException ex) {
            return -1;
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) {
                return -1;
            }
            log.warn("读取对象大小失败：key={} err={}", objectKey, ex.getMessage());
            return -1;
        }
    }

    @Override
    public String presignedDownloadUrl(String objectKey, String fileName, int ttlSec) {
        GetObjectRequest request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .responseContentDisposition(contentDisposition(fileName))
                .build();
        return presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(Math.max(60, ttlSec)))
                .getObjectRequest(request)
                .build()).url().toString();
    }

    @Override
    public byte[] readHead(String objectKey, int maxBytes) {
        if (maxBytes <= 0) {
            return new byte[0];
        }
        try (java.io.InputStream in = client.getObject(GetObjectRequest.builder()
                .bucket(bucket).key(objectKey).range("bytes=0-" + (maxBytes - 1)).build())) {
            return in.readNBytes(maxBytes);
        } catch (NoSuchKeyException ex) {
            return new byte[0];
        } catch (Exception ex) {
            log.warn("读取对象头部失败：key={} err={}", objectKey, ex.toString());
            return new byte[0];
        }
    }

    @Override
    public Path materialize(String objectKey, Path target) {
        try {
            client.getObject(GetObjectRequest.builder().bucket(bucket).key(objectKey).build(),
                    ResponseTransformer.toFile(target));
            return target;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "下载对象失败：" + ex.getMessage());
        }
    }

    @Override
    public void writePart(String objectKey, int partNumber, InputStream body) {
        throw new BizException(ErrorCode.BAD_REQUEST, "MinIO 模式不接受后端代传分片");
    }

    @Override
    public void delete(String objectKey) {
        try {
            client.deleteObject(builder -> builder.bucket(bucket).key(objectKey));
        } catch (Exception ex) {
            log.warn("删除对象失败：key={} err={}", objectKey, ex.toString());
        }
    }

    private static String contentDisposition(String fileName) {
        String safe = isBlank(fileName) ? "download" : fileName.replaceAll("[\\r\\n\"\\\\]", "_");
        return "attachment; filename=\"" + safe + "\"";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
