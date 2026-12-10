package com.duco.dto;

import com.duco.model.InsurancePolicy;

import java.util.List;

public record CobResultResponse(
        String patientId,
        InsurancePolicy primaryPlan,
        InsurancePolicy secondaryPlan,
        String reason,
        List<String> warnings,
        boolean reviewRequired
) {
    public CobResultResponse {
        warnings = List.copyOf(warnings);
    }
}
