package com.aida.channel.service;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.config.AidaProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * OpenClaw 接入桥（P0/P1）：把 AIDA 的 ACP 入口写进 OpenClaw 配置。
 *
 * <p>只做三件事：探测 state 目录、备份并更新 openclaw.json 的 acpx agent 条目、
 * 启动 Gateway。微信/QQ 的扫码登录与"会话绑定"仍由用户在 OpenClaw 里完成——
 * 那是腾讯账号授权，不能代办。</p>
 *
 * <p>安全：stateDir 与启动脚本只能来自配置或页面显式指定，接口不接受任意命令；
 * 配置文件先备份再写，写失败不影响既有配置。</p>
 */
@Service
public class OpenClawBridgeService {

    private static final Logger log = LoggerFactory.getLogger(OpenClawBridgeService.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final AidaProperties props;
    private final ObjectMapper mapper;

    public OpenClawBridgeService(AidaProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public record OpenClawStatus(String stateDir, String configPath, boolean configExists,
                                 boolean configured, String wechatPeer, String qqPeer,
                                 String gatewayCmd, boolean gatewayCmdExists) {
    }

    public record ConfigureRequest(String stateDir, String wechatPeer, String qqPeer) {
    }

    public record ConfigureResult(String configPath, String backupPath, String tokenPath,
                                  boolean wechatConfigured, boolean qqConfigured) {
    }

    /** state 目录优先级：页面指定 → 环境变量 → 配置 → ~/.openclaw。 */
    public Path stateDir(String requested) {
        String candidate = firstNonBlank(requested,
                System.getenv("OPENCLAW_STATE_DIR"),
                props.getChannel().getOpenclawStateDir());
        if (candidate == null || candidate.isBlank()) {
            candidate = Path.of(System.getProperty("user.home"), ".openclaw").toString();
        }
        return Path.of(candidate).toAbsolutePath().normalize();
    }

    public OpenClawStatus status(String requested) {
        Path dir = stateDir(requested);
        Path config = dir.resolve("openclaw.json");
        boolean exists = Files.isRegularFile(config);
        String wechat = "";
        String qq = "";
        boolean configured = false;
        if (exists) {
            try {
                JsonNode root = mapper.readTree(config.toFile());
                JsonNode agents = agents(root);
                wechat = peerOf(agents, "aida-agent");
                qq = peerOf(agents, "aida-agent-qq");
                configured = commandOf(agents, "aida-agent").contains("aida-acp.cmd")
                        || commandOf(agents, "aida-agent").contains("aida-agent.exe");
            } catch (Exception ex) {
                log.warn("读取 OpenClaw 配置失败：{}", ex.toString());
            }
        }
        Path cmd = gatewayCmd(dir);
        return new OpenClawStatus(dir.toString(), config.toString(), exists, configured,
                wechat, qq, cmd.toString(), Files.isRegularFile(cmd));
    }

    /**
     * 写入/更新配置：先备份，再改两个 agent 条目，最后原子替换。
     *
     * <p>只保留 channel/peer 两个参数；后端地址和令牌由 acp_server 自动发现，
     * 重装 AIDA 或端口漂移都不需要再改这里。</p>
     */
    public ConfigureResult configure(ConfigureRequest request) {
        Path dir = stateDir(request.stateDir());
        Path config = dir.resolve("openclaw.json");
        String install = props.getChannel().getInstallDir() == null
                ? "" : props.getChannel().getInstallDir().trim();
        if (install.isBlank()) {
            throw new BizException(ErrorCode.CONFIG_INVALID, "未配置 AIDA 安装目录（AIDA_INSTALL_DIR）");
        }
        Path script = Path.of(install, "aida-acp.cmd").toAbsolutePath().normalize();
        if (!Files.isRegularFile(script)) {
            throw new BizException(ErrorCode.CONFIG_INVALID, "安装目录下缺少 aida-acp.cmd：" + script);
        }

        try {
            Files.createDirectories(dir);
            JsonNode root = Files.isRegularFile(config)
                    ? mapper.readTree(config.toFile()) : mapper.createObjectNode();
            if (!(root instanceof ObjectNode objectRoot)) {
                throw new BizException(ErrorCode.CONFIG_INVALID, "openclaw.json 根节点不是对象");
            }

            String backup = "";
            if (Files.isRegularFile(config)) {
                Path target = dir.resolve("openclaw.json.bak-" + STAMP.format(LocalDateTime.now()));
                Files.copy(config, target, StandardCopyOption.REPLACE_EXISTING);
                backup = target.toString();
            }

            ObjectNode plugins = ensureObject(objectRoot, "plugins");
            ObjectNode entries = ensureObject(plugins, "entries");
            ObjectNode acpx = ensureObject(entries, "acpx");
            ObjectNode acpxConfig = ensureObject(acpx, "config");
            ObjectNode agents = ensureObject(acpxConfig, "agents");
            String wechat = firstNonBlank(request.wechatPeer(), peerOf(agents, "aida-agent"), "");
            String qq = firstNonBlank(request.qqPeer(), peerOf(agents, "aida-agent-qq"), "");
            updateAgent(agents, "aida-agent", "WECHAT", wechat, script);
            updateAgent(agents, "aida-agent-qq", "QQ", qq, script);

            Path temp = dir.resolve("openclaw.json.tmp");
            Files.writeString(temp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(objectRoot)
                    + System.lineSeparator(), StandardCharsets.UTF_8);
            try {
                Files.move(temp, config, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                // 跨分区/受限文件系统不支持原子替换：退化成普通覆盖
                Files.move(temp, config, StandardCopyOption.REPLACE_EXISTING);
            }

            // 令牌文件仍同步一份，兼容旧配置/外部脚本；新配置不再依赖它
            Path tokenPath = dir.resolve("aida-internal.token");
            Files.writeString(tokenPath, props.getAgent().getInternalToken() == null
                    ? "" : props.getAgent().getInternalToken(), StandardCharsets.US_ASCII);
            log.info("OpenClaw 接入配置已更新：config={} backup={} wechat={} qq={}",
                    config, backup, mask(wechat), mask(qq));
            return new ConfigureResult(config.toString(), backup, tokenPath.toString(),
                    !wechat.isBlank(), !qq.isBlank());
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "写入 OpenClaw 配置失败：" + ex.getMessage());
        }
    }

    /** 启动 Gateway：只运行配置里指定的脚本，不接收页面传来的任意命令。 */
    public boolean startGateway(String requested) {
        Path dir = stateDir(requested);
        Path cmd = gatewayCmd(dir);
        if (!Files.isRegularFile(cmd)) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "找不到 Gateway 启动脚本：" + cmd + "。请在弹窗里指定脚本路径。");
        }
        try {
            new ProcessBuilder("cmd", "/c", "start", "\"AIDA OpenClaw\"", "\"" + cmd + "\"")
                    .directory(dir.toFile())
                    .start();
            log.info("已请求启动 OpenClaw Gateway：{}", cmd);
            return true;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "启动失败：" + ex.getMessage());
        }
    }

    private Path gatewayCmd(Path dir) {
        String configured = props.getChannel().getOpenclawGatewayCmd();
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        return dir.resolve("run-gateway.cmd").toAbsolutePath().normalize();
    }

    private void updateAgent(ObjectNode agents, String name, String channel, String peer, Path script) {
        ObjectNode agent = ensureObject(agents, name);
        agent.put("command", script.toString().replace('\\', '/'));
        ArrayNode args = mapper.createArrayNode();
        args.add("--channel").add(channel);
        if (peer != null && !peer.isBlank()) {
            args.add("--peer").add(peer);
        }
        agent.set("args", args);
    }

    private JsonNode agents(JsonNode root) {
        JsonNode plugins = root.path("plugins").path("entries").path("acpx").path("config").path("agents");
        return plugins.isObject() ? plugins : mapper.createObjectNode();
    }

    private String commandOf(JsonNode agents, String name) {
        JsonNode command = agents.path(name).path("command");
        return command.isTextual() ? command.asText() : "";
    }

    private String peerOf(JsonNode agents, String name) {
        JsonNode args = agents.path(name).path("args");
        if (!args.isArray()) {
            return "";
        }
        for (int i = 0; i < args.size() - 1; i++) {
            if ("--peer".equals(args.get(i).asText())) {
                return args.get(i + 1).asText();
            }
        }
        return "";
    }

    private ObjectNode ensureObject(ObjectNode parent, String name) {
        JsonNode child = parent.get(name);
        if (child instanceof ObjectNode object) {
            return object;
        }
        ObjectNode created = mapper.createObjectNode();
        parent.set(name, created);
        return created;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String mask(String value) {
        if (value == null || value.length() <= 6) {
            return "";
        }
        return value.substring(0, 6) + "***";
    }
}
