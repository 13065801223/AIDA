package com.aida.common;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolationException;
import org.apache.catalina.connector.ClientAbortException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

import java.util.stream.Collectors;

/**
 * 全局异常处理：所有 REST 出口都收敛成 {@link Result}，并带上 traceId。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Result<Void>> handleBiz(BizException ex) {
        ErrorCode code = ex.getErrorCode();
        log.warn("biz exception: code={}, msg={}", code.code(), ex.getMessage());
        return ResponseEntity.status(code.httpStatus())
                .body(Result.fail(code, ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleInvalid(MethodArgumentNotValidException ex) {        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(this::formatFieldError)
                .collect(Collectors.joining("; "));
        log.warn("validation failed: {}", detail);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Result.fail(ErrorCode.VALIDATION_FAILED, detail.isBlank() ? ErrorCode.VALIDATION_FAILED.message() : detail));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Result<Void>> handleConstraint(ConstraintViolationException ex) {
        log.warn("constraint violation: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Result.fail(ErrorCode.VALIDATION_FAILED, ex.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class,
            IllegalArgumentException.class})
    public ResponseEntity<Result<Void>> handleBadRequest(Exception ex) {
        log.warn("bad request: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Result.fail(ErrorCode.BAD_REQUEST, ex.getMessage()));
    }

    /**
     * 客户端在 SSE/异步响应中途断开（刷新页面、关标签、切网络）。
     *
     * <p>这不是服务端错误：连接已经不可写，任何响应体都送不出去。这里**必须**返回 null，
     * 让 Spring 直接结束处理——否则会走到兜底 handler，试图往
     * {@code text/event-stream} 响应里写 JSON {@code Result}，抛出
     * {@code HttpMessageNotWritableException} 再刷一条 WARN。</p>
     */
    @ExceptionHandler({AsyncRequestNotUsableException.class, ClientAbortException.class})
    public ResponseEntity<Result<Void>> handleClientAbort(Exception ex,
                                                          HttpServletRequest request,
                                                          HttpServletResponse response) {
        log.debug("客户端已断开，忽略本次写入失败：{} {}", request.getMethod(), request.getRequestURI());
        return null;
    }

    /** 判断异常链里是否有"客户端主动断开"的特征。 */
    private boolean isClientAbort(Throwable ex) {
        Throwable cursor = ex;
        for (int depth = 0; cursor != null && depth < 6; depth++) {
            if (cursor instanceof org.springframework.web.context.request.async.AsyncRequestNotUsableException) {
                return true;
            }
            String message = cursor.getMessage();
            if (message != null) {
                String lowered = message.toLowerCase(java.util.Locale.ROOT);
                if (message.contains("中止") || lowered.contains("aborted")
                        || lowered.contains("broken pipe") || lowered.contains("connection reset")) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    /**
     * 方法级鉴权失败（{@code @PreAuthorize}）：必须落成 403，不能落到 500。
     *
     * <p>Security 的 {@code accessDeniedHandler} 只拦"过滤器链里的拒绝"，
     * 方法级拒绝是在控制器调用时抛的异常，走的是 MVC 异常解析——不显式处理
     * 就会变成"权限不足 → 系统内部错误"，前端只能显示"服务器错误"。</p>
     */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<Result<Void>> handleAccessDenied(
            org.springframework.security.access.AccessDeniedException ex) {
        log.warn("权限不足：{}", ex.getMessage());
        return ResponseEntity.status(ErrorCode.FORBIDDEN.httpStatus())
                .body(Result.fail(ErrorCode.FORBIDDEN));
    }

    @ExceptionHandler(org.springframework.security.core.AuthenticationException.class)
    public ResponseEntity<Result<Void>> handleAuthentication(
            org.springframework.security.core.AuthenticationException ex) {
        log.warn("认证失败：{}", ex.getMessage());
        return ResponseEntity.status(ErrorCode.UNAUTHORIZED.httpStatus())
                .body(Result.fail(ErrorCode.UNAUTHORIZED));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnexpected(Exception ex,
                                                         HttpServletRequest request,
                                                         HttpServletResponse response) {
        // 响应已提交（SSE 已开始推流）时无路可退：写不进去，也不能再改状态码。
        // 客户端断开（切页、刷新、网络抖动）是流的正常生命周期，不该刷 WARN：
        // 真正的异常仍然保留 WARN，便于排障。
        if (response.isCommitted()) {
            if (isClientAbort(ex)) {
                log.debug("事件流客户端已断开：{} {}", request.getMethod(), request.getRequestURI());
            } else {
                log.warn("响应已提交，无法回写错误体：{} {} err={}",
                        request.getMethod(), request.getRequestURI(), ex.toString());
            }
            return null;
        }
        log.error("unexpected error", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Result.fail(ErrorCode.SYSTEM_ERROR));
    }

    private String formatFieldError(FieldError error) {
        return error.getField() + ": " + error.getDefaultMessage();
    }
}
