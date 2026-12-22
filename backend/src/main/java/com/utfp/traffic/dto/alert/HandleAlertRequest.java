package com.utfp.traffic.dto.alert;

import jakarta.validation.constraints.NotBlank;

public record HandleAlertRequest(@NotBlank String handleNote, Integer version) {
    public HandleAlertRequest(String handleNote) {
        this(handleNote, null);
    }
}
