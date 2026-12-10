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
