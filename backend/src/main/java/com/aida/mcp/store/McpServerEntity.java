package com.aida.mcp.store;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * MCP 服务（账号级，SPEC §6.1 外的 M5 扩展表）。
 *
 * <p>密钥列存 AES-GCM 密文（AAD 绑定 {@code mcp:<id>}），任何接口都不返回明文；
 * 明文只在两处出现：① 探测连接时下发给 agent 的进程参数；② 每次 run 的 payload。</p>
 */
@Data
@TableName("mcp_server")
public class McpServerEntity {

    @TableId(type = IdType.INPUT)
    private String id;

    @TableField("user_id")
    private String userId;

    /** 工具名前缀：mcp__&lt;server_key&gt;__&lt;tool&gt;。创建后不可改，否则历史 tool_call 对不上。 */
    @TableField("server_key")
    private String serverKey;

    @TableField("display_name")
    private String displayName;

    /** amap / bocha / context7 / everything / custom */
    @TableField("template_key")
    private String templateKey;

    /** stdio / http / sse */
    private String transport;

    private String command;

    @TableField("args_json")
    private String argsJson;

    private String url;

    /** JSON 对象密文；特殊键 {@code AIDA_MCP_KEY} 用于 url / header 里的 {key} 占位符。 */
    @TableField("env_enc")
    private String envEnc;

    @TableField("headers_enc")
    private String headersEnc;

    @TableField("allow_tools")
    private String allowTools;

    @TableField("tools_json")
    private String toolsJson;

    private Boolean enabled;

    /** UP / DOWN / UNKNOWN / DISABLED */
    @TableField("last_status")
    private String lastStatus;

    @TableField("last_error")
    private String lastError;

    @TableField("last_probe_at")
    private LocalDateTime lastProbeAt;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    @TableLogic
    @TableField("del_status")
    private Integer delStatus;

    @TableField("del_by")
    private String delBy;
}
