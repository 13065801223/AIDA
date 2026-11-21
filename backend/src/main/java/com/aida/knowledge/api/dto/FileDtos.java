package com.aida.knowledge.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;

import java.util.List;

/**
 * 大文件直传的请求/响应（SPEC §12.1）。
 *
 * <p>前端只声明"要传什么"，不声明"存哪"：{@code objectKey} 由后端生成，
 * 否则任何人都能把对象写到别人的目录下。</p>
 */
public final class FileDtos {

    private FileDtos() {
    }

    public record PresignRequest(
            @NotBlank String name,
            @PositiveOrZero long size,
            String mime,
            String sha256,
            /** KB（默认，进解析流水线）/ CHAT（聊天附件，只挂消息）。 */
            String purpose
    ) {
        /** 旧调用方（M3 的知识库上传）不关心用途：保持 4 参构造，等价于 KB。 */
        public PresignRequest(String name, long size, String mime, String sha256) {
            this(name, size, mime, sha256, null);
        }
    }

    /** 一片的直传地址；本地模式下 url 指回后端自己的分片接口。 */
    public record PartTicket(int partNumber, String url) {
    }

    public record PresignResponse(
            String fileId,
            String objectKey,
            String mode,
            int partSize,
            int totalParts,
            List<PartTicket> parts
    ) {
    }

    public record UploadState(String fileId, String status, int partSize, int totalParts, List<Integer> received) {
    }

    public record CompletePart(int partNumber, String etag) {
    }

    public record CompleteRequest(String fileId, List<CompletePart> parts) {
    }

    public record CompleteResponse(String fileId, String documentId, long sizeBytes, String documentStatus) {
    }
}
