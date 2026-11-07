package com.aida.common;

/**
 * 错误码分段（见 SPEC §5.4）：
 * <pre>
 * 0      成功
 * 1xxxx  通用（参数、鉴权、限流）
 * 2xxxx  会话/消息
 * 3xxxx  Run（超时、取消、并发上限）
 * 4xxxx  权限/审批
 * 5xxxx  Agent 运行时
 * 6xxxx  文件/知识库
 * 7xxxx  授权 License
 * 9xxxx  系统/未知
 * </pre>
 */
public enum ErrorCode {

    SUCCESS(0, "ok", 200),

    BAD_REQUEST(10001, "请求参数不合法", 400),
    VALIDATION_FAILED(10002, "参数校验失败", 400),
    UNAUTHORIZED(10003, "未认证或凭证已失效", 401),
    FORBIDDEN(10004, "无权访问", 403),
    LOGIN_FAILED(10005, "用户名或密码错误", 401),
    RATE_LIMITED(10006, "请求过于频繁", 429),

    RUN_NOT_FOUND(30001, "run 不存在或已过期", 404),
    RUN_CANCELLED(30002, "run 已取消", 409),
    RUN_TIMEOUT(30003, "run 超时", 504),

    AGENT_UNAVAILABLE(50001, "Agent 服务不可用", 502),
    AGENT_STREAM_ERROR(50002, "Agent 流式输出异常", 502),

    SYSTEM_ERROR(90001, "系统内部错误", 500),
    CONFIG_INVALID(90002, "配置不完整或非法", 500);

    private final int code;
    private final String message;
    private final int httpStatus;

    ErrorCode(int code, String message, int httpStatus) {
        this.code = code;
        this.message = message;
        this.httpStatus = httpStatus;
    }

    public int code() {
        return code;
    }

    public String message() {
        return message;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
