package com.aida.knowledge.api;

import com.aida.common.Result;
import com.aida.rbac.PermissionCode;
import com.aida.knowledge.api.dto.FileDtos;
import com.aida.knowledge.service.FileService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;

/**
 * 大文件上传（SPEC §12.1）。
 *
 * <pre>
 * POST /files/presign                声明文件 → 拿每一片的直传地址
 * GET  /files/{id}/upload            续传：已收到哪些片
 * PUT  /files/{id}/parts/{n}         本地模式收片（MinIO 模式由浏览器直传）
 * POST /files/complete               合并 + 校验 + 投递解析
 * GET  /files/{id}/download-url      临时下载地址（MinIO）或 null（本地）
 * GET  /files/{id}/content           本地模式的流式下载
 * </pre>
 */
@Tag(name = "文件上传")
@RestController
@RequestMapping("/api/v1/files")
@PreAuthorize("hasAuthority('" + PermissionCode.KNOWLEDGE_READ + "')")
public class FileController {

    private final FileService fileService;

    public FileController(FileService fileService) {
        this.fileService = fileService;
    }

    @Operation(summary = "申请分片直传地址（objectKey 由后端生成）")
    @PostMapping("/presign")

    @PreAuthorize("hasAuthority('" + PermissionCode.KNOWLEDGE_WRITE + "')")
    public Result<FileDtos.PresignResponse> presign(@Valid @RequestBody FileDtos.PresignRequest request,
                                                    Authentication authentication) {
        return Result.ok(fileService.presign(user(authentication), request));
    }

    @Operation(summary = "上传状态（断点续传用：返回已收到的分片号）")
    @GetMapping("/{fileId}/upload")
    public Result<FileDtos.UploadState> state(@PathVariable String fileId, Authentication authentication) {
        return Result.ok(fileService.state(fileId, user(authentication)));
    }

    /** 本地模式的分片接收：MinIO 模式不会走到这里。 */
    @Operation(summary = "上传一片（本地存储模式，PUT 原始字节）")
    @PutMapping(value = "/{fileId}/parts/{partNumber}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)

    @PreAuthorize("hasAuthority('" + PermissionCode.KNOWLEDGE_WRITE + "')")
    public Result<Void> uploadPart(@PathVariable String fileId, @PathVariable int partNumber,
                                   jakarta.servlet.http.HttpServletRequest request,
                                   Authentication authentication) throws IOException {
        try (InputStream body = request.getInputStream()) {
            fileService.writePart(fileId, partNumber, user(authentication), body);
        }
        return Result.ok();
    }

    @Operation(summary = "合并分片并投递解析任务")
    @PostMapping("/complete")

    @PreAuthorize("hasAuthority('" + PermissionCode.KNOWLEDGE_WRITE + "')")
    public Result<FileDtos.CompleteResponse> complete(@RequestBody FileDtos.CompleteRequest request,
                                                      Authentication authentication) {
        if (request.fileId() == null || request.fileId().isBlank()) {
            throw new com.aida.common.BizException(com.aida.common.ErrorCode.BAD_REQUEST, "缺少 fileId");
        }
        return Result.ok(fileService.complete(request.fileId(), user(authentication), request.parts()));
    }

    @Operation(summary = "临时下载地址")
    @GetMapping("/{fileId}/download-url")
    public Result<String> downloadUrl(@PathVariable String fileId, Authentication authentication) {
        return Result.ok(fileService.downloadUrl(fileId, user(authentication)));
    }

    /** 本地模式的下载：不暴露 bucket 这类概念，直接流式下发。 */
    @Operation(summary = "下载文件（本地存储模式）")
    @GetMapping("/{fileId}/content")
    public ResponseEntity<Resource> content(@PathVariable String fileId, Authentication authentication) {
        Path path = fileService.localPath(fileId, user(authentication));
        Resource resource = new FileSystemResource(path);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(resource);
    }

    @Operation(summary = "删除文件（软删 + 清对象）")
    @DeleteMapping("/{fileId}")

    @PreAuthorize("hasAuthority('" + PermissionCode.KNOWLEDGE_WRITE + "')")
    public Result<Void> delete(@PathVariable String fileId, Authentication authentication) {
        String user = user(authentication);
        fileService.delete(fileId, user, user);
        return Result.ok();
    }

    private static String user(Authentication authentication) {
        return authentication == null ? "" : authentication.getName();
    }
}
