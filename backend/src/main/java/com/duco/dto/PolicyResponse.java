package com.duco.dto;

import com.duco.model.InsurancePolicy;

import java.util.List;

public record PolicyResponse(
        String patientId,
        List<InsurancePolicy> policies
) {
    public PolicyResponse {
        policies = List.copyOf(policies);
    }
}
