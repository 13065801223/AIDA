package com.aida.permission.domain;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 内置分级规则（SPEC §8.1 判定顺序的第 1、3 步）。
 *
 * <p>与 agent 侧只读副本 {@code aida_agent/policy/builtin.py} 对齐。
 * **这里是唯一权威副本**——agent 那份只能收紧，不能放宽。</p>
 *
 * <h2>为什么是"黑名单"而不是"白名单"</h2>
 *
 * <p>早期版本用只读命令白名单：任何不在表里的命令都要审批。实践中这条路走不通——
 * 命令空间是开放的（每个项目、每种工具链都有自己的 CLI），白名单永远补不完，
 * 结果就是"什么都要点一次批准"，用户最后干脆不用。而且那条正则还有 bug：尾部
 * 字符集不含空格，{@code tasklist | findstr /i x} 这种带参数的命令全被判成 CONFIRM。</p>
 *
 * <p>现在的口径：</p>
 * <ol>
 *   <li><b>DENY</b>（硬拒绝，任何规则都改不了）：格式化磁盘、改注册表、关机重启、
 *       分区、删系统目录；</li>
 *   <li><b>CONFIRM</b>（问一下）：删除 / 移动 / 重命名、结束进程、PowerShell 管理动词
 *       ——也就是"不可逆或影响面大"的那一类；</li>
 *   <li><b>ALLOW</b>：其余一律放行，包括读文件、查进程、跑构建/测试、写工作目录里的文件。</li>
 * </ol>
 *
 * <p>这个取舍是有意的：本工具是**本机个人助手**，用户要的是能干活。真正的安全边界
 * 在"不可逆操作必须让人看一眼"，而不是"猜哪些命令安全"。</p>
 */
public final class BuiltinRules {

    // -- Gate 1: 硬拒绝（子串匹配，大小写不敏感；宁可误杀，模型可换说法） --------
    private static final List<String> HARD_DENY = List.of(
            "rm -rf /", "mkfs", "dd if=", "> /dev/sda",
            "format ", "format.com", "format c:", "format d:",
            "shutdown", "logoff", "reboot",
            "stop-computer", "restart-computer",
            "reg add", "reg delete", "reg import", "reg load",
            "reg restore", "reg unload",
            "bcdedit", "diskpart", "vssadmin delete", "cipher /w",
            "set-mppreference", "suspend-bitlocker"
    );

    /** 系统目录标记：删除类命令指向这些位置直接硬拒绝。 */
    private static final List<String> SYSTEM_DIR_MARKERS = List.of(
            "c:\\windows", "%systemroot%", "c:\\program files",
            "c:\\program files (x86)", "system32", "c:\\users\\all users"
    );

    /** 删除 / 移动 / 重命名（不可逆，必须问）。 */
    private static final Pattern DESTRUCTIVE_WORD = Pattern.compile(
            "(?i)(?:^|[;&|]\\s*)(?:del|erase|rd|rmdir|rm|ren|rename|move|mv|"
                    + "remove-item|move-item|rename-item)(?=\\s|$|[;&|])");

    /** {@code find . -delete} / {@code -exec rm} 这类"藏起来的删除"。 */
    private static final Pattern DELETE_FLAG = Pattern.compile(
            "(?i)(?:^|\\s)-(?:delete|exec|execdir|ok|okdir)\\b");

    /** git 里会丢东西的子命令。 */
    private static final Pattern GIT_DESTRUCTIVE = Pattern.compile(
            "(?i)\\bgit\\s+(?:branch\\s+-[dD]|tag\\s+-d|stash\\s+(?:drop|clear)|clean\\b)");

    private static final Pattern KILL_WORD = Pattern.compile(
            "(?i)\\b(?:taskkill|kill|taskkill\\.exe|stop-process|pskill)\\b");

    /**
     * PowerShell 管理动词（Set-Item / Remove-Item…）。
     *
     * <p>只认**首字母大写**的规范 cmdlet 写法，且要求出现在命令位置。否则
     * {@code git branch new-branch} 里的 {@code new-branch} 会被当成 {@code New-*}
     * 误判成管理操作——这个误判在真实使用中出现过。</p>
     */
    private static final Pattern POWERSHELL_ADMIN_VERB = Pattern.compile(
            "(?<![A-Za-z])(?:Set|New|Remove|Stop|Restart|Invoke|Disable|Enable|"
                    + "Clear|Reset|Uninstall|Install|Write|Out|Rename|Move)-[A-Za-z]+");

    /**
     * 名字长得像管理动词、实际只读/只输出的 cmdlet。
     *
     * <p>2026-11-20 实测：模型为了 UTF-8 输出把每条命令包成
     * {@code powershell -Command "...; Set-Location D:\repo; git log"}，
     * {@code Set-Location}（等于 cd）、{@code Write-Output}、{@code Out-String}
     * 全部命中上面的 {@link #POWERSHELL_ADMIN_VERB}，一个日报任务弹了 8 次审批。</p>
     *
     * <p>做法是扫管理动词前先把这些**确知无副作用**的名字替换成 {@code echo}，
     * 其余 {@code Out-File}（写文件）、{@code Remove-Item}（删）保持原样被拦。</p>
     */
    private static final Pattern POWERSHELL_READONLY_CMDLET = Pattern.compile(
            "(?<![A-Za-z])(?:Set-Location|Write-Output|Write-Host|Write-Verbose|"
                    + "Write-Warning|Write-Debug|Write-Information|Write-Progress|Write-Error|"
                    + "Out-String|Out-Host|Out-Null|Out-GridView|Out-Default|Start-Sleep)"
                    + "(?![A-Za-z])");

    /** 形如 {@code 2>&1} 的流合并；它里面的 {@code &} 会把分段切碎，先剔掉。 */
    private static final Pattern STREAM_MERGE = Pattern.compile("\\d?>&\\d");

    /**
     * 常见只读命令：**只用于生成更可读的原因**（"只读命令：tasklist" vs "常规命令：xxx"），
     * 不再参与放行判定。
     */
    private static final Set<String> READ_ONLY = Set.of(
            "dir", "ls", "ll", "la", "tree", "cd", "chdir", "pwd", "type", "cat",
            "more", "head", "tail", "wc", "stat", "file", "du", "df", "where",
            "which", "findstr", "grep", "rg", "egrep", "fgrep", "sort", "uniq",
            "cut", "tr", "diff", "fc", "cmp", "jq",
            "tasklist", "netstat", "ipconfig", "systeminfo", "whoami", "hostname",
            "ver", "vol", "arp", "ping", "nslookup", "tracert", "pathping", "echo"
    );

    private BuiltinRules() {
    }

    public record Draft(PermissionLevel level, String reason) {
    }

    // ------------------------------------------------------------------ 硬拒绝

    /** 命中硬拒绝模式则返回原因，否则 null。 */
    public static String hardDenyHit(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        String lowered = command.toLowerCase(Locale.ROOT);
        for (String pattern : HARD_DENY) {
            if (lowered.contains(pattern)) {
                return "命令包含硬拒绝模式 '" + pattern + "'";
            }
        }
        return null;
    }

    /**
     * bash 的完整硬拒绝判定（判定顺序的第 1 步）。
     *
     * <p>包含两类，都必须先于 DB 规则：</p>
     * <ol>
     *   <li>灾难性命令模式（格式化/注册表/关机/磁盘分区）；</li>
     *   <li>删除/移动/重命名类命令指向系统目录——这条**曾经**只写在默认级别里，
     *       结果被一条 {@code bash → ALLOW} 的 DB 规则整条绕过。现在归到硬拒绝，
     *       任何规则都不能放行。</li>
     * </ol>
     */
    public static String hardDenyBash(String command) {
        String hit = hardDenyHit(command);
        if (hit != null) {
            return hit;
        }
        if (command == null || command.isBlank()) {
            return null;
        }
        if (DESTRUCTIVE_WORD.matcher(command).find()) {
            String lowered = command.toLowerCase(Locale.ROOT);
            for (String marker : SYSTEM_DIR_MARKERS) {
                if (lowered.contains(marker)) {
                    return "删除/移动类命令指向系统目录";
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ bash

    /**
     * bash 分级：**只拦不可逆操作**，其余放行。
     *
     * <p>顺序：硬拒绝 → 删除/移动/重命名 → 结束进程 → PowerShell 管理动词 → 放行。</p>
     */
    public static Draft classifyBash(String command) {
        if (command == null || command.isBlank()) {
            return new Draft(PermissionLevel.DENY, "空命令");
        }
        // 分段是按 & | ; 切的，2>&1 里的 & 会把一条命令切碎，先剔掉流合并
        String normalized = STREAM_MERGE.matcher(command).replaceAll("");

        String hard = hardDenyBash(normalized);
        if (hard != null) {
            return new Draft(PermissionLevel.DENY, hard);
        }

        // 判定用的副本：把只读 cmdlet 抹成 echo，避免 Set-Location 之类被当成管理操作。
        // 原始 normalized 仍用于生成"执行了什么"的可读原因（heads）。
        String scan = POWERSHELL_READONLY_CMDLET.matcher(normalized).replaceAll("echo");

        if (DESTRUCTIVE_WORD.matcher(scan).find()) {
            return new Draft(PermissionLevel.CONFIRM, "删除/移动/重命名操作（不可逆）");
        }
        if (DELETE_FLAG.matcher(scan).find()) {
            return new Draft(PermissionLevel.CONFIRM, "命令带 -delete/-exec 参数，会删除文件或执行命令");
        }
        if (GIT_DESTRUCTIVE.matcher(scan).find()) {
            return new Draft(PermissionLevel.CONFIRM, "git 删除类操作（丢分支/标签/未跟踪文件）");
        }
        if (KILL_WORD.matcher(scan).find()) {
            return new Draft(PermissionLevel.CONFIRM, "结束进程操作");
        }
        if (POWERSHELL_ADMIN_VERB.matcher(scan).find()) {
            return new Draft(PermissionLevel.CONFIRM, "PowerShell 管理操作（会改系统状态）");
        }

        Set<String> heads = new LinkedHashSet<>();
        boolean readOnlyOnly = true;
        for (String segment : segments(normalized)) {
            String head = describeHead(segment);
            if (head.isEmpty()) {
                continue;
            }
            heads.add(head);
            readOnlyOnly &= READ_ONLY.contains(head);
        }
        String names = String.join("、", heads);
        if (heads.isEmpty()) {
            return new Draft(PermissionLevel.ALLOW, "常规命令");
        }
        return new Draft(PermissionLevel.ALLOW,
                (readOnlyOnly ? "只读命令：" : "常规命令：") + names);
    }

    // ------------------------------------------------------------------ 分词工具

    private static List<String> segments(String command) {
        List<String> parts = new ArrayList<>();
        for (String segment : command.split("[;&|]+")) {
            String trimmed = segment.trim();
            if (!trimmed.isEmpty()) {
                parts.add(trimmed);
            }
        }
        return parts;
    }

    /** 极简分词：只处理引号与空白，够取首词即可。 */
    private static List<String> tokenize(String segment) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
                continue;
            }
            if (ch == '"' || ch == '\'') {
                quote = ch;
                continue;
            }
            if (Character.isWhitespace(ch)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(ch);
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /** 首词基名：去目录、去 .exe、转小写。 */
    private static String baseName(String token) {
        String text = token.replace('\\', '/');
        int cut = text.lastIndexOf('/');
        if (cut >= 0) {
            text = text.substring(cut + 1);
        }
        text = text.toLowerCase(Locale.ROOT);
        return text.endsWith(".exe") ? text.substring(0, text.length() - 4) : text;
    }

    private static String describeHead(String segment) {
        List<String> tokens = tokenize(segment.trim());
        return tokens.isEmpty() ? "" : baseName(tokens.get(0));
    }

    // ------------------------------------------------------------------ 写路径

    /**
     * 写文件分级：**只有系统目录才问**。
     *
     * <p>早先的口径是"用户主目录之外一律 CONFIRM"，但项目通常在 D:、工作区在别处，
     * 结果每一行代码的写入都要点一次批准。现在：系统目录（Windows / Program Files）
     * 仍然要问，其它路径直接放行。</p>
     */
    public static Draft classifyWritePath(String rawPath, Path homeDir) {
        if (rawPath == null || rawPath.isBlank()) {
            return new Draft(PermissionLevel.DENY, "空路径");
        }
        Path path;
        try {
            path = Path.of(rawPath.strip().replaceAll("^\"|\"$", ""));
            if (!path.isAbsolute()) {
                path = homeDir.resolve(path);
            }
            path = path.normalize().toAbsolutePath();
        } catch (RuntimeException ex) {
            return new Draft(PermissionLevel.DENY, "无法解析路径：" + rawPath);
        }

        if (isSystemDir(path)) {
            return new Draft(PermissionLevel.CONFIRM, "写入系统目录（Windows / Program Files）");
        }
        if (path.getParent() == null) {
            return new Draft(PermissionLevel.CONFIRM, "写入磁盘根目录");
        }
        if (path.equals(homeDir) || path.startsWith(homeDir)) {
            return new Draft(PermissionLevel.ALLOW, "写入用户目录内");
        }
        return new Draft(PermissionLevel.ALLOW, "写入普通路径");
    }

    /** 目标是否位于 Windows / Program Files 等系统区。 */
    public static boolean isSystemDir(Path path) {
        List<Path> markers = new ArrayList<>();
        collectMarker(markers, "SystemRoot");
        collectMarker(markers, "ProgramFiles");
        collectMarker(markers, "ProgramFiles(x86)");
        collectMarker(markers, "ProgramW6432");
        for (Path marker : markers) {
            if (path.equals(marker) || path.startsWith(marker)) {
                return true;
            }
        }
        return false;
    }

    private static void collectMarker(List<Path> target, String envName) {
        String raw = System.getenv(envName);
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            target.add(Path.of(raw).normalize().toAbsolutePath());
        } catch (RuntimeException ignored) {
            // 环境变量异常时不参与判定，交给后续规则
        }
    }

    /** 只读命令表（仅用于生成原因文案，不参与放行判定）。 */
    public static Set<String> readOnlyCommands() {
        return READ_ONLY;
    }

    /** 硬拒绝表只读视图（测试与文档用）。 */
    public static Map<String, Object> describe() {
        return Map.of("hardDenyPatterns", HARD_DENY, "systemDirMarkers", SYSTEM_DIR_MARKERS,
                "readOnlyCommands", READ_ONLY);
    }
}
