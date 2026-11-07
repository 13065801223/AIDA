package com.aida.run.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record EchoRequest(
        @NotBlank(message = "text 不能为空")
        @Size(max = 2000, message = "text 最长 2000 字符")
        String text
) {
}
