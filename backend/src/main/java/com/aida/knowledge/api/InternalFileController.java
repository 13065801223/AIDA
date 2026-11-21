package com.aida.knowledge.api;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.knowledge.service.FileService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * agent 取文件内容（M3.5 P0）：{@code GET /internal/v1/files/{id}/content?userId=}。
 *
 * <p>为什么不让 backend 把图片 base64 塞进 run 请求：一张 1.5MB 的图 base64 后
 * 是 2MB 的 JSON 字段，20MB 的文档更夸张——既过一遍 Java 堆，也让 agent 的请求
 * 解析变成内存黑洞。这里改成流式：agent 要什么自己来拿，边读边写。</p>
 *
 * <p>三道校验：{@code InternalAuthFilter} 验令牌与回环来源、这里再验文件归属，
 * 以及状态必须是 COMPLETE（UPLOADING 的文件读出来是残缺的）。</p>
 */
@Tag(name = "内部-文件内容")
@RestController
@RequestMapping("/internal/v1")
public class InternalFileController {

    private static final Logger log = LoggerFactory.getLogger(InternalFileController.class);

    private final FileService fileService;

    public InternalFileController(FileService fileService) {
        this.fileService = fileService;
    }

    @Operation(summary = "流式读取文件内容（仅内部回环）")
    @GetMapping("/files/{fileId}/content")
    public ResponseEntity<StreamingResponseBody> content(@PathVariable String fileId,
                                                         @RequestParam String userId) {
        // 内部接口没有登录态：userId 必须由调用方带上，缺了就等于跳过归属校验
        if (userId == null || userId.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "内部读取文件必须带 userId");
        }
        FileService.ContentSource source = fileService.openContent(fileId, userId);
        Path path = source.path();
        long length;
        try {
            length = Files.size(path);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.FILE_STORAGE_ERROR, "读取文件大小失败：" + ex.getMessage());
        }
        StreamingResponseBody body = output -> {
            try (InputStream in = Files.newInputStream(path)) {
                in.transferTo(output);
            } finally {
                if (source.temporary()) {
                    try {
                        Files.deleteIfExists(path);
                    } catch (Exception ex) {
                        log.debug("清理临时文件失败：{} err={}", path, ex.toString());
                    }
                }
            }
        };
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_LENGTH, Long.toString(length))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(body);
    }
}
