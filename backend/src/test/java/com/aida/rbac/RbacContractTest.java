package com.aida.rbac;

import com.aida.common.BizException;
import com.aida.common.ErrorCode;
import com.aida.common.OwnershipGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 权限点清单、归属判定与"代码/迁移不漂移"（M5-P3）。
 *
 * <p>这几个断言的价值都在"上线半年后"：权限点写错一个字母是 403 或 200 的差别，
 * 而归属判定散在六个 feature 里，只有统一入口 + 一条断言才能保证语义一致。</p>
 */
class RbacContractTest {

    @Test
    @DisplayName("迁移脚本里必须有全部权限点，且 ADMIN 拥有全部")
    void migrationCoversEveryPermission() throws Exception {
        Path sql = Path.of("src/main/resources/db/migration/mysql/V11__m5_rbac_sandbox_memory.sql");
        assertThat(sql).exists();
        String text = Files.readString(sql, StandardCharsets.UTF_8);

        for (String code : PermissionCode.ALL) {
            assertThat(text)
                    .as("迁移里缺少权限点 %s（代码有、数据没有 → 该接口永远 403）", code)
                    .contains("'" + code + "'");
        }
        // ADMIN 是"按 SELECT 插入全部"，只要权限点表齐了它自然齐；
        // 这里断言那句话还在——把它改成手写枚举就等于给以后加权限点埋坑
        assertThat(text).contains("SELECT CONCAT('rp_admin_'");
    }

    @Test
    @DisplayName("USER 角色不该拿到这几类高危权限点")
    void userRoleHasNoDangerousPermissions() throws Exception {
        Path sql = Path.of("src/main/resources/db/migration/mysql/V11__m5_rbac_sandbox_memory.sql");
        String text = Files.readString(sql, StandardCharsets.UTF_8);
        int userBlock = text.indexOf("('rp_user_model_read'");
        assertThat(userBlock).isGreaterThan(0);
        String userRows = text.substring(userBlock);

        List<String> forbidden = List.of("'model:write'", "'permission:write'", "'audit:read'",
                "'channel:write'", "'mcp:write'", "'user:read'", "'user:write'");
        for (String code : forbidden) {
            assertThat(userRows)
                    .as("USER 角色不应包含 %s", code)
                    .doesNotContain(code);
        }
    }

    @Test
    @DisplayName("归属判定：别人的资源一律 403，系统上下文放行")
    void ownershipRules() {
        assertThatCode(() -> OwnershipGuard.check("u1", "u1", "会话")).doesNotThrowAnyException();
        // 系统上下文（内部接口 / 定时任务）：userId 为空，不做归属判定
        assertThatCode(() -> OwnershipGuard.check(null, "u1", "会话")).doesNotThrowAnyException();
        assertThatCode(() -> OwnershipGuard.check("", "u1", "会话")).doesNotThrowAnyException();

        assertThatThrownBy(() -> OwnershipGuard.check("u1", "u2", "会话"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("他人的会话")
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.FORBIDDEN);
    }

    @Test
    @DisplayName("多用户开关关闭时有专门的错误码（桌面版不打哑谜）")
    void multiUserDisabledHasDedicatedCode() {
        assertThat(ErrorCode.MULTI_USER_DISABLED.httpStatus()).isEqualTo(409);
        assertThat(ErrorCode.MULTI_USER_DISABLED.code()).isEqualTo(10007);
    }
}
