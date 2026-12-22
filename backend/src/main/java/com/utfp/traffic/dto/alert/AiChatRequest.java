package com.utfp.traffic.dto.alert;

import jakarta.validation.constraints.NotBlank;

public record AiChatRequest(@NotBlank String question) {}
