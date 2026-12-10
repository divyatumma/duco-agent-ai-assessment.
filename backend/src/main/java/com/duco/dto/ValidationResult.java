package com.duco.dto;

import java.util.List;

public record ValidationResult(
        boolean reviewRequired,
        List<String> issues
) {

    public ValidationResult {
        issues = List.copyOf(issues);
    }
}
