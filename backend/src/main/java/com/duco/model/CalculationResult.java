package com.duco.model;

import java.math.BigDecimal;
import java.util.List;

public record CalculationResult(
        Status status,
        boolean reviewRequired,
        BigDecimal billedAmount,
        BigDecimal eligibleExpense,
        PlanCalculation primaryPlan,
        PlanCalculation secondaryPlan,
        BigDecimal totalInsurerPayment,
        BigDecimal outOfPocket,
        List<String> warnings
) {

    public CalculationResult {
        warnings = List.copyOf(warnings);
    }

    public enum Status {
        COMPLETE,
        MANUAL_REVIEW_REQUIRED
    }
}
