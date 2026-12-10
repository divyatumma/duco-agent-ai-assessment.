package com.duco.dto;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalyzeClaimRequestTest {

    private static ValidatorFactory validatorFactory;
    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        validator = validatorFactory.getValidator();
    }

    @AfterAll
    static void closeValidatorFactory() {
        validatorFactory.close();
    }

    @Test
    void rejectsProcedureTotalThatDoesNotMatchClaimAmount() {
        AnalyzeClaimRequest request = request("100.00", "60.00", "30.00");

        assertTrue(validator.validate(request).stream()
                .anyMatch(violation -> violation.getMessage()
                        .equals("Procedure billed amounts must add up to the claim billed amount")));
    }

    @Test
    void acceptsMatchingProcedureTotalRegardlessOfDecimalScale() {
        AnalyzeClaimRequest request = request("100.0", "60.00", "40.000");

        assertTrue(validator.validate(request).isEmpty());
    }

    @Test
    void acceptsSurgeryLineItemsThatAddUpToTheBilledTotal() {
        AnalyzeClaimRequest request = amountsOnlyRequest(
                "450000.00",
                "350000.00",
                "100000.00"
        );

        assertFalse(hasProcedureTotalsViolation(request));
    }

    @Test
    void rejectsNegativeClaimAndProcedureAmounts() {
        AnalyzeClaimRequest negativeClaim = amountsOnlyRequest("-100.00", "60.00", "40.00");
        AnalyzeClaimRequest negativeProcedure = amountsOnlyRequest("100.00", "-10.00", "110.00");

        assertTrue(hasViolationAt(negativeClaim, "claimAmount"));
        assertTrue(hasViolationAt(negativeProcedure, "procedures[0].amount"));
    }

    @Test
    void rejectsNegativeRequestedAmount() {
        AnalyzeClaimRequest request = new AnalyzeClaimRequest(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                new BigDecimal("100.00"),
                new BigDecimal("-1.00"),
                List.of(new AnalyzeClaimRequest.ProcedureRequest(
                        null,
                        null,
                        null,
                        new BigDecimal("100.00")
                )),
                null,
                null,
                null
        );

        assertTrue(hasViolationAt(request, "requestedAmount"));
    }

    private AnalyzeClaimRequest amountsOnlyRequest(
            String claimAmount,
            String firstProcedureAmount,
            String secondProcedureAmount
    ) {
        return new AnalyzeClaimRequest(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                new BigDecimal(claimAmount),
                null,
                List.of(
                        new AnalyzeClaimRequest.ProcedureRequest(
                                null, null, null, new BigDecimal(firstProcedureAmount)),
                        new AnalyzeClaimRequest.ProcedureRequest(
                                null, null, null, new BigDecimal(secondProcedureAmount))
                ),
                null,
                null,
                null
        );
    }

    private boolean hasProcedureTotalsViolation(AnalyzeClaimRequest request) {
        return validator.validate(request).stream()
                .anyMatch(violation -> violation.getConstraintDescriptor()
                        .getAnnotation()
                        .annotationType() == ProcedureTotalsMatch.class);
    }

    private boolean hasViolationAt(AnalyzeClaimRequest request, String propertyPath) {
        return validator.validate(request).stream()
                .anyMatch(violation -> violation.getPropertyPath().toString().equals(propertyPath));
    }

    private AnalyzeClaimRequest request(String claimAmount, String firstProcedureAmount,
                                        String secondProcedureAmount) {
        return new AnalyzeClaimRequest(
                "patient-1",
                "Patient One",
                "medical",
                "Verified diagnosis",
                true,
                LocalDate.parse("2026-04-01"),
                new BigDecimal(claimAmount),
                List.of(
                        new AnalyzeClaimRequest.ProcedureRequest(
                                "97161", "PT evaluation", true, new BigDecimal(firstProcedureAmount)),
                        new AnalyzeClaimRequest.ProcedureRequest(
                                "97110", "Therapeutic exercise", true, new BigDecimal(secondProcedureAmount))
                )
        );
    }
}
