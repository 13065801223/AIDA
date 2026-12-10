package com.aida.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record LoginRequest(
        @NotBlank(message = "用户名不能为空")
        @Size(max = 64, message = "用户名过长")
        String username,

        @NotBlank(message = "密码不能为空")
        @Size(max = 128, message = "密码过长")
        String password,

        /** 记住此设备：签发硬件绑定的免登录凭据（桌面版默认开）。 */
        boolean remember
) {
}
