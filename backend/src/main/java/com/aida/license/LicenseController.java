package com.aida.license;

import com.aida.common.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 授权管理（M5-P6）。
 *
 * <p>读状态对所有登录用户开放（界面要显示"只读中，点这里激活"）；
 * 激活/移除仅 ADMIN——它等同于"改这台机器的售卖状态"。</p>
 */
@Tag(name = "授权")
@RestController
@RequestMapping("/api/v1/license")
public class LicenseController {

    private final LicenseService licenseService;

    public LicenseController(LicenseService licenseService) {
        this.licenseService = licenseService;
    }

    @Operation(summary = "当前授权状态与硬件指纹")
    @GetMapping
    public Result<LicenseStatus> status() {
        return Result.ok(licenseService.status());
    }

    @Operation(summary = "激活授权码")
    @PostMapping("/activate")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<LicenseStatus> activate(@Valid @RequestBody ActivateRequest request) {
        return Result.ok(licenseService.activate(request.license()));
    }

    @Operation(summary = "移除本机授权")
    @PostMapping("/deactivate")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<LicenseStatus> deactivate() {
        return Result.ok(licenseService.deactivate());
    }

    public record ActivateRequest(@NotBlank String license) {
    }
}
