package com.aida.mcp.domain;

import java.util.List;

/**
 * 预置模板：把"某个服务要怎么写配置"固化成代码，界面只让用户填一个 API Key。
 *
 * <p>为什么不做成"任意命令输入框"：{@code command} 是本地任意命令执行接口，
 * 开放给终端用户等于开放 RCE。模板化之后，启动器只可能是 {@code npx} / {@code node} /
 * {@code uvx}，参数来自这里而不是用户输入。真要跑任意命令，走部署期
 * {@code mcp.json}（那是部署者行为，不是终端用户行为）。</p>
 *
 * <p>{@code {key}} 是密钥占位符：URL / 请求头里含它时，运行期用解密出来的
 * {@code AIDA_MCP_KEY} 替换——这样 Key 永远不落库的明文字段。</p>
 */
public enum McpTemplate {

    AMAP("amap", "高德地图", McpTransport.HTTP, "", List.of(),
            "https://mcp.amap.com/mcp?key={key}", AuthMode.URL, "",
            "地理编码 / POI 搜索 / 路径规划 / 天气（远程 MCP，官方推荐 Streamable HTTP）"),

    BOCHA("bocha", "博查搜索", McpTransport.STDIO, "@aida/bocha", List.of(),
            "", AuthMode.ENV, "BOCHA_API_KEY",
            "全网搜索与引用结果。走 AIDA 内置连接器（直连博查 REST 接口），"
                    + "不需要 uvx / Python 3.12 / GitHub —— 官网的 pip 包依赖已断裂、源码在国内常拉不下来"),

    CONTEXT7("context7", "Context7 文档", McpTransport.STDIO, "npx",
            List.of("-y", "@upstash/context7-mcp@4.9.1"),
            "", AuthMode.NONE, "",
            "第三方库文档检索（无需 Key）"),

    EVERYTHING("everything", "MCP 示例服务", McpTransport.STDIO, "npx",
            List.of("-y", "@modelcontextprotocol/server-everything@2.4.0"),
            "", AuthMode.NONE, "",
            "官方参考实现，含 echo / get-sum，用于自检链路"),

    CUSTOM("custom", "自定义", McpTransport.STDIO, "", List.of(),
            "", AuthMode.NONE, "",
            "自己填启动器（npx / node / uvx）或远程地址；Key 填在高级项里");

    /** 密钥放哪。 */
    public enum AuthMode {
        /** 不需要密钥。 */
        NONE,
        /** 作为环境变量下发给子进程（stdio 用）。 */
        ENV,
        /** 替换 URL 里的 {key}（远程服务用，如高德）。 */
        URL,
        /** 替换请求头里的 {key}（自定义远程服务用）。 */
        HEADER
    }

    private final String key;
    private final String displayName;
    private final McpTransport transport;
    private final String command;
    private final List<String> args;
    private final String url;
    private final AuthMode authMode;
    private final String secretName;
    private final String description;

    McpTemplate(String key, String displayName, McpTransport transport, String command,
                List<String> args, String url, AuthMode authMode, String secretName,
                String description) {
        this.key = key;
        this.displayName = displayName;
        this.transport = transport;
        this.command = command;
        this.args = args;
        this.url = url;
        this.authMode = authMode;
        this.secretName = secretName;
        this.description = description;
    }

    public static McpTemplate parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return CUSTOM;
        }
        String key = raw.trim().toLowerCase();
        for (McpTemplate item : values()) {
            if (item.key.equals(key)) {
                return item;
            }
        }
        return CUSTOM;
    }

    public String key() {
        return key;
    }

    public String displayName() {
        return displayName;
    }

    public McpTransport transport() {
        return transport;
    }

    public String command() {
        return command;
    }

    public List<String> args() {
        return args;
    }

    public String url() {
        return url;
    }

    public AuthMode authMode() {
        return authMode;
    }

    public String secretName() {
        return secretName;
    }

    public String description() {
        return description;
    }
}
