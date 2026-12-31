package com.utfp.traffic.dto.alert;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record HandleAlertRequest(
        @NotBlank(message = "处置记录不能为空")
        @Size(max = 5000, message = "处置记录长度不能超过 5000 字符")
        String handleNote,
        Integer version) {
    public HandleAlertRequest(String handleNote) {
        this(handleNote, null);
    }
}
