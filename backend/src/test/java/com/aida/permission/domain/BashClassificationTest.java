package com.aida.permission.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * bash 分类：只读 PowerShell 命令不能被当成"管理操作"。
 *
 * <p>回归背景（2026-11-20 实测）：模型为 UTF-8 把命令包成
 * {@code powershell -Command "...; Set-Location <repo>; git log"}，
 * 一条日报任务因此弹了 8 次审批。这里的用例锁住"只读放行、写入仍拦"的边界。</p>
 */
class BashClassificationTest {

    private static PermissionLevel level(String command) {
        return BuiltinRules.classifyBash(command).level();
    }

    @Test
    @DisplayName("只读/只输出的 PowerShell 调用放行")
    void readOnlyPowerShellIsAllowed() {
        assertThat(level("[Console]::OutputEncoding=[Text.Encoding]::UTF8; "
                + "Set-Location D:\\parctice\\AIDA; git branch -a -v; git status -s"))
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(level("Get-Content -Encoding UTF8 C:\\temp\\aida_log.txt | Out-String -Width 200"))
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(level("Write-Output ([Environment]::GetFolderPath('Desktop'))"))
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(level("Set-Location D:\\parctice\\AIDA"))
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(level("Start-Sleep -Seconds 1; Write-Host done"))
                .isEqualTo(PermissionLevel.ALLOW);
    }

    @Test
    @DisplayName("真正会改状态的 cmdlet 仍然要确认")
    void mutatingCmdletsStillConfirm() {
        assertThat(level("Remove-Item C:\\temp\\x.txt -Force")).isEqualTo(PermissionLevel.CONFIRM);
        assertThat(level("Out-File -FilePath C:\\temp\\x.txt -InputObject hi"))
                .isEqualTo(PermissionLevel.CONFIRM);
        assertThat(level("Set-Content -Path C:\\temp\\x.txt -Value hi"))
                .isEqualTo(PermissionLevel.CONFIRM);
        assertThat(level("Stop-Process -Id 1234")).isEqualTo(PermissionLevel.CONFIRM);
        assertThat(level("Move-Item a.txt b.txt")).isEqualTo(PermissionLevel.CONFIRM);
        // 只读前缀不能把后面的删除"洗白"
        assertThat(level("Set-Location D:\\x; Remove-Item y.txt"))
                .isEqualTo(PermissionLevel.CONFIRM);
    }

    @Test
    @DisplayName("cmd 写法与硬拒绝不受影响")
    void cmdStyleUnchanged() {
        assertThat(level("cd /d D:\\parctice\\AIDA && git log -n 5 --oneline"))
                .isEqualTo(PermissionLevel.ALLOW);
        assertThat(level("shutdown /s /t 0")).isEqualTo(PermissionLevel.DENY);
    }
}
