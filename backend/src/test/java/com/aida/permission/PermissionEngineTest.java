package com.aida.permission;

import com.aida.permission.domain.PermissionLevel;
import com.aida.permission.service.PermissionEngine;
import com.aida.permission.store.PermRuleEntity;
import com.aida.permission.store.PermRuleMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 权限引擎单测（SPEC §8.1 判定顺序 + §8.4 规则同源）。
 *
 * <p>用例与 agent 侧 {@code tests/test_policy.py} 的 CASES 一一对应：
 * 两侧规则只要有一条漂移，这里就会红。</p>
 */
class PermissionEngineTest {

    private PermissionEngine engineWith(List<PermRuleEntity> rules) {
        PermRuleMapper mapper = Mockito.mock(PermRuleMapper.class);
        when(mapper.selectList(any())).thenReturn(rules == null ? List.of() : rules);
        return new PermissionEngine(mapper, new ObjectMapper());
    }

    @ParameterizedTest(name = "bash: {0} -> {1}")
    @CsvSource({
            // 只读 / 查询：一律放行
            "dir,ALLOW",
            "cd Desktop,ALLOW",
            "whoami,ALLOW",
            "git status,ALLOW",
            "git log --oneline -5,ALLOW",
            "ipconfig /all,ALLOW",
            "tasklist | findstr /i notepad,ALLOW",
            "dir /b src,ALLOW",
            "ls -la,ALLOW",
            "cat package.json,ALLOW",
            "grep -rn TODO src,ALLOW",
            "netstat -ano,ALLOW",
            "find . -name pom.xml,ALLOW",
            "dir 2>&1,ALLOW",
            // 写文件、构建、跑脚本：放行（写路径另有系统目录限制）
            "echo hi > out.txt,ALLOW",
            "dir > list.txt,ALLOW",
            "mkdir build,ALLOW",
            "copy a.txt b.txt,ALLOW",
            "python script.py,ALLOW",
            "python -m pytest,ALLOW",
            "npm run build,ALLOW",
            "pip install requests,ALLOW",
            "curl https://example.com,ALLOW",
            "git branch new-branch,ALLOW",
            "git push origin main,ALLOW",
            "git remote add origin https://x,ALLOW",
            "java -version,ALLOW",
            "node --version,ALLOW",
            "docker ps -a,ALLOW",
            // 只有不可逆操作才问
            "del Desktop/a.txt,CONFIRM",
            "rmdir build,CONFIRM",
            "move Desktop/a.txt D:/backup,CONFIRM",
            "rm -rf node_modules,CONFIRM",
            "find . -name x -delete,CONFIRM",
            "git branch -D feature,CONFIRM",
            "git clean -fd,CONFIRM",
            "taskkill /IM notepad.exe,CONFIRM",
            "powershell -Command Remove-Item x,CONFIRM",
            // 灾难性操作硬拒绝，任何规则都改不了
            "shutdown /s /t 0,DENY",
            "format c:,DENY",
            "mkfs.ext4 /dev/sda,DENY",
            "diskpart,DENY",
            "del C:\\Windows\\System32\\drivers\\etc\\hosts,DENY"
    })
    @DisplayName("bash 命令分级与 agent 侧规则一致")
    void classifiesBash(String command, String expected) {
        PermissionEngine engine = engineWith(null);
        PermissionEngine.Decision decision = engine.decide("bash", Map.of("command", command), "WEB");
        assertThat(decision.level()).isEqualTo(PermissionLevel.valueOf(expected));
        assertThat(decision.reason()).isNotBlank();
    }

    @Test
    @DisplayName("需要确认时，原因里要写清楚为什么")
    void bashConfirmReasonExplainsWhy() {
        PermissionEngine engine = engineWith(null);
        PermissionEngine.Decision decision = engine.decide("bash",
                Map.of("command", "del build\\app.jar"), "WEB");
        assertThat(decision.level()).isEqualTo(PermissionLevel.CONFIRM);
        assertThat(decision.reason()).contains("删除");
    }

    @Test
    @DisplayName("删除系统目录是硬拒绝，任何规则都不能覆盖")
    void systemDirDeleteIsHardDeny() {
        // 即使 DB 里有一条"bash 全部放行"的规则，硬拒绝也必须先命中
        PermRuleEntity allowAll = rule("r1", "bash", "(?i).*", "ALLOW", 1);
        PermissionEngine engine = engineWith(List.of(allowAll));

        PermissionEngine.Decision decision = engine.decide("bash",
                Map.of("command", "del C:\\Windows\\System32\\drivers\\etc\\hosts"), "WEB");
        assertThat(decision.level()).isEqualTo(PermissionLevel.DENY);
        assertThat(decision.source()).isEqualTo("HARD_DENY");
    }

    @Test
    @DisplayName("空命令直接拒绝")
    void emptyCommandIsDenied() {
        PermissionEngine engine = engineWith(null);
        assertThat(engine.decide("bash", Map.of("command", "  "), "WEB").level())
                .isEqualTo(PermissionLevel.DENY);
    }

    @Test
    @DisplayName("DB 规则优先于工具默认级别")
    void databaseRuleOverridesToolDefault() {
        PermRuleEntity rule = rule("r2", "clipboard_set", "", "CONFIRM", 10);
        PermissionEngine engine = engineWith(List.of(rule));

        PermissionEngine.Decision decision = engine.decide("clipboard_set",
                Map.of("content", "hi"), "WEB");
        assertThat(decision.level()).isEqualTo(PermissionLevel.CONFIRM);
        assertThat(decision.source()).isEqualTo("BUILTIN");
        assertThat(decision.ruleId()).isEqualTo("r2");
    }

    @Test
    @DisplayName("写用户目录内放行，写系统目录要确认")
    void writePathScope() {
        PermissionEngine engine = engineWith(null);
        String home = System.getProperty("user.home");

        assertThat(engine.decide("write_file", Map.of("path", home + "/Desktop/a.txt"), "WEB").level())
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(engine.decide("write_file",
                Map.of("path", "C:/Windows/System32/drivers/etc/hosts"), "WEB").level())
                .isEqualTo(PermissionLevel.CONFIRM);
    }

    @Test
    @DisplayName("未知工具保守默认 CONFIRM")
    void unknownToolDefaultsToConfirm() {
        PermissionEngine engine = engineWith(null);
        PermissionEngine.Decision decision = engine.decide("brand_new_tool", Map.of(), "WEB");
        assertThat(decision.level()).isEqualTo(PermissionLevel.CONFIRM);
        assertThat(decision.reason()).contains("brand_new_tool");
    }

    @Test
    @DisplayName("只读工具默认放行")
    void readOnlyToolsAreAllowed() {
        PermissionEngine engine = engineWith(null);
        assertThat(engine.decide("list_dir", Map.of("path", "."), "WEB").level())
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(engine.decide("system_info", Map.of(), "WEB").level())
                .isEqualTo(PermissionLevel.ALLOW);
    }

    @Test
    @DisplayName("非法正则的规则被跳过，不影响其它判定")
    void invalidPatternDoesNotBreakEngine() {
        PermRuleEntity broken = rule("r3", "*", "([unclosed", "DENY", 1);
        PermissionEngine engine = engineWith(List.of(broken));
        assertThat(engine.decide("list_dir", Map.of("path", "."), "WEB").level())
                .isEqualTo(PermissionLevel.ALLOW);
    }

    private static PermRuleEntity rule(String id, String tool, String pattern, String level, int priority) {
        PermRuleEntity entity = new PermRuleEntity();
        entity.setId(id);
        entity.setToolName(tool);
        entity.setPattern(pattern);
        entity.setLevel(level);
        entity.setPriority(priority);
        entity.setEnabled(true);
        entity.setEntryScope("ALL");
        entity.setSource("BUILTIN");
        entity.setSubject("*");
        return entity;
    }
}
