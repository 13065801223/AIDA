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
    /** 桌面版单用户模式：多账号接口"存在但用不上"，明确告诉调用方，而不是 404 猜。 */
    MULTI_USER_DISABLED(10007, "当前为单用户模式，不支持多账号管理", 409),
    /** 首次启动：库里一个账号都没有，前端必须先走"创建管理员"。 */
    SETUP_REQUIRED(10008, "首次使用，请先创建管理员账号", 412),
    SETUP_ALREADY_DONE(10009, "管理员账号已存在，不能重复初始化", 409),
    /** 设备凭据失效（换机/过期/退出登录）：前端回登录页，不是错误弹窗。 */
    DEVICE_TOKEN_INVALID(10010, "本机免登录凭据已失效，请重新登录", 401),

    SESSION_NOT_FOUND(20001, "会话不存在", 404),
    MESSAGE_EMPTY(20002, "消息内容不能为空", 400),

    RUN_NOT_FOUND(30001, "run 不存在或已过期", 404),
    RUN_CANCELLED(30002, "run 已取消", 409),
    RUN_TIMEOUT(30003, "run 超时", 504),
    RUN_BUSY(30004, "同一会话上一条消息还在执行，请等待完成", 409),
    RUN_STEP_LIMIT(30005, "步数超过上限", 409),
    RUN_INTERRUPTED(30006, "run 因服务重启被中断", 409),
    RUN_TOKEN_LIMIT(30007, "token 用量超过上限", 409),
    SCHEDULE_NOT_FOUND(30011, "定时任务不存在", 404),
    SCHEDULE_CRON_INVALID(30012, "cron 表达式不合法", 400),
    TASK_NOT_FOUND(30013, "后台任务不存在或已过期", 404),

    APPROVAL_NOT_FOUND(40001, "审批单不存在", 404),
    APPROVAL_EXPIRED(40002, "审批已超时，已自动拒绝", 409),
    APPROVAL_ALREADY_DECIDED(40003, "审批单已被处理，不可重复使用", 409),
    APPROVAL_MISMATCH(40004, "审批摘要与待执行内容不一致", 409),
    PERMISSION_DENIED(40005, "操作被权限策略拒绝", 403),

    MODEL_NOT_CONFIGURED(50003, "尚未配置可用模型", 412),
    MODEL_KEY_INVALID(50004, "模型密钥解密失败，请重新填写 API Key", 500),

    AGENT_UNAVAILABLE(50001, "Agent 服务不可用", 502),
    AGENT_STREAM_ERROR(50002, "Agent 流式输出异常", 502),

    KB_DOCUMENT_NOT_FOUND(60001, "文档不存在或已删除", 404),
    KB_STATUS_INVALID(60002, "文档状态不允许该操作", 409),
    KB_TYPE_NOT_ALLOWED(60003, "不支持的文件类型", 415),
    KB_TOO_LARGE(60004, "文件超过大小上限", 413),
    KB_EMBEDDING_NOT_CONFIGURED(60005, "尚未配置 embedding 模型", 412),
    KB_CHUNK_NOT_FOUND(60006, "片段不存在或已删除", 404),
    FILE_NOT_FOUND(60011, "文件不存在或已删除", 404),
    FILE_UPLOAD_INCOMPLETE(60012, "分片未上传完整", 409),
    FILE_STORAGE_ERROR(60013, "对象存储操作失败", 502),

    ATTACHMENT_TOO_MANY(60021, "附件数量超过上限", 400),
    ATTACHMENT_TOO_LARGE(60022, "附件超过大小上限", 413),
    ATTACHMENT_TYPE_NOT_ALLOWED(60023, "不支持的附件类型", 415),
    ATTACHMENT_NOT_READY(60024, "附件尚未上传完成", 409),

    // 8xxxx：IM 远程入口（M4）。SPEC §5.4 未预留该段，按"新功能新段"处理，见 M4 总结偏离点
    CHANNEL_DENIED(80001, "该账号不在白名单，指令已丢弃", 403),
    CHANNEL_RATE_LIMITED(80002, "远程指令过于频繁，请稍后再试", 429),
    CHANNEL_OTP_REQUIRED(80003, "该操作需要一次性口令", 401),
    CHANNEL_OTP_MISMATCH(80004, "口令错误", 401),
    CHANNEL_OTP_LOCKED(80005, "口令连续错误，已锁定", 423),
    CHANNEL_OTP_EXPIRED(80006, "口令已超时，请重新发起操作", 410),
    CHANNEL_PIN_NOT_SET(80007, "尚未设置审批 PIN，无法远程执行高危操作", 412),
    CHANNEL_DISABLED(80008, "远程入口未启用", 412),

    // 7xxxx：授权（SPEC §5.4 预留段，M5-P6 启用）
    LICENSE_REQUIRED(70001, "未授权：当前为只读模式，激活后可写入", 403),
    LICENSE_INVALID(70002, "授权文件格式或签名无效", 400),
    LICENSE_EXPIRED(70003, "授权已过期，请续期后重新激活", 403),
    LICENSE_FINGERPRINT_MISMATCH(70004, "授权与本机硬件指纹不符", 403),
    LICENSE_NOT_CONFIGURED(70005, "授权模块未正确配置（缺少公钥）", 500),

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
