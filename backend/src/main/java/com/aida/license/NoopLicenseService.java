package com.aida.license;


import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 未启用授权时的实现（默认）：恒为已授权，不产生任何限制。
 *
 * <p>为什么默认关闭：AIDA 的默认形态是"装在自己电脑上的个人 Agent"，
 * 给个人版加一层激活墙只会增加售后；授权模块面向的是要按席位收费的
 * 企业发行版，由部署方显式打开。</p>
 */
@Service
@ConditionalOnProperty(prefix = "aida.license", name = "enabled", havingValue = "false", matchIfMissing = true)
public class NoopLicenseService implements LicenseService {

    @Override
    public LicenseStatus status() {
        return new LicenseStatus(false, true, false, HardwareFingerprint.current(),
                "", "", List.of(), "DISABLED");
    }

    @Override
    public LicenseStatus activate(String licenseText) {
        // 关闭状态下激活是空操作：返回当前状态，调用方不需要分支
        return status();
    }

    @Override
    public LicenseStatus deactivate() {
        return status();
    }

    @Override
    public boolean readOnly() {
        return false;
    }
}
