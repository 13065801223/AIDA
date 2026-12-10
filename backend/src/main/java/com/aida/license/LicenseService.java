package com.aida.license;

/**
 * 授权服务（SPEC §2.2 的 {@code LicenseService}）。
 *
 * <p>两个实现：{@code NoopLicenseService}（默认，恒授权）与
 * {@code FileLicenseService}（Ed25519 签名证书 + 硬件指纹 + 只读降级）。</p>
 */
public interface LicenseService {

    LicenseStatus status();

    /** 激活一段授权码；校验失败抛 {@code BizException}，成功返回新状态。 */
    LicenseStatus activate(String licenseText);

    /** 移除本机授权（回到未激活）。 */
    LicenseStatus deactivate();

    /** 便捷判定：写操作是否应被拦截。 */
    boolean readOnly();
}
