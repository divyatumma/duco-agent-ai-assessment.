package com.duco.model;

import java.util.List;

public record CobDecision(
        InsurancePolicy primaryPlan,
        InsurancePolicy secondaryPlan,
        String reason,
        List<String> warnings,
        boolean manualReviewRequired
) {

    public CobDecision {
        warnings = List.copyOf(warnings);
    }
}
