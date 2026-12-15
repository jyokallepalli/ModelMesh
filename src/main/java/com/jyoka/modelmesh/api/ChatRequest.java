package com.jyoka.modelmesh.api;

import jakarta.validation.constraints.NotBlank;

public record ChatRequest(@NotBlank String prompt, String clientId) {}
