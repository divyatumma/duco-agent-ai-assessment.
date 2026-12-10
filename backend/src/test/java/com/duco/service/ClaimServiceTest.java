package com.duco.service;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.exception.ClaimNotReadyForLettersException;
import com.duco.exception.ClaimNotFoundException;
import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.duco.model.InsurancePolicy;
import com.duco.model.PlanCalculation;
import com.duco.repository.ClaimResultRepository;
import com.duco.repository.ClaimResultRepository.StoredClaim;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClaimServiceTest {

    private AuthorizationLetterService authorizationLetterService;

    @Test
    void reportsAnalyzedOnlyAfterCalculationCompletes() {
        InsurancePolicy primary = policy("policy-a", "Insurer2");
        InsurancePolicy secondary = policy("policy-b", "Insurer1");
        CobDecision decision = new CobDecision(primary, secondary, "Subscriber plan is primary.", List.of(), false);
        PlanCalculation primaryCalculation = planCalculation("80.00");
        PlanCalculation secondaryCalculation = planCalculation("10.00");
        CalculationResult calculation = new CalculationResult(
                CalculationResult.Status.COMPLETE,
                false,
                new BigDecimal("100.00"),
                new BigDecimal("100.00"),
                primaryCalculation,
                secondaryCalculation,
                new BigDecimal("90.00"),
                new BigDecimal("10.00"),
                List.of()
        );
        ClaimService claimService = service(primary, secondary, decision, calculation);
        ClaimResultResponse response = claimService.analyze(request());

        assertEquals("VALIDATED", response.status());
        assertFalse(response.reviewRequired());
        assertEquals("Insurer2", response.primaryInsurer());
        assertEquals(new BigDecimal("80.00"), response.primaryPayment());
        assertEquals(new BigDecimal("10.00"), response.secondaryPayment());
        assertEquals(new BigDecimal("10.00"), response.patientResponsibility());
        assertSame(response, claimService.findByClaimId(response.claimId()).orElseThrow());
        assertSame(response, claimService.getResult(response.claimId()));

        var letters = claimService.generateLetters(response.claimId());
        assertEquals(response.claimId(), letters.claimId());
        verify(authorizationLetterService).generateLetters(response.claimId());
    }

    @Test
    void withholdsPaymentFiguresWhenCalculationRequiresReview() {
        InsurancePolicy primary = policy("policy-a", "Insurer2");
        CobDecision decision = new CobDecision(primary, null, "Only one policy found.", List.of(), false);
        CalculationResult calculation = new CalculationResult(
                CalculationResult.Status.MANUAL_REVIEW_REQUIRED,
                true,
                new BigDecimal("100.00"),
                null,
                null,
                null,
                null,
                null,
                List.of("Coverage rules are missing.")
        );
        ClaimService claimService = service(primary, null, decision, calculation);
        ClaimResultResponse response = claimService.analyze(request());

        assertEquals("REVIEW_REQUIRED", response.status());
        assertTrue(response.reviewRequired());
        assertNull(response.primaryPayment());
        assertNull(response.secondaryPayment());
        assertNull(response.patientResponsibility());
        assertEquals(Optional.of(response), claimService.findByClaimId(response.claimId()));
    }

    @Test
    void refusesLettersWhenDiagnosisIsNotVerified() {
        InsurancePolicy primary = policy("policy-a", "Insurer2");
        InsurancePolicy secondary = policy("policy-b", "Insurer1");
        CobDecision decision = new CobDecision(primary, secondary, "Subscriber plan is primary.", List.of(), false);
        CalculationResult calculation = new CalculationResult(
                CalculationResult.Status.COMPLETE,
                false,
                new BigDecimal("100.00"),
                new BigDecimal("100.00"),
                planCalculation("80.00"),
                planCalculation("10.00"),
                new BigDecimal("90.00"),
                new BigDecimal("10.00"),
                List.of()
        );
        AnalyzeClaimRequest unverifiedRequest = new AnalyzeClaimRequest(
                "AARAV001",
                "Aarav Sen",
                "SURGERY",
                "Complete ACL tear",
                false,
                LocalDate.parse("2026-04-01"),
                new BigDecimal("100.00"),
                request().procedures()
        );
        ClaimService claimService = service(primary, secondary, decision, calculation, unverifiedRequest);
        ClaimResultResponse response = claimService.analyze(unverifiedRequest);

        doThrow(new ClaimNotReadyForLettersException("Diagnosis is not verified."))
                .when(authorizationLetterService)
                .generateLetters(anyString());
        assertThrows(
                ClaimNotReadyForLettersException.class,
                () -> claimService.generateLetters(response.claimId())
        );
    }

    @Test
    void preservesCalculatedAmountsWhenReviewIsStillRequired() {
        InsurancePolicy primary = policy("policy-a", "Insurer2");
        InsurancePolicy secondary = policy("policy-b", "Insurer1");
        CobDecision decision = new CobDecision(primary, secondary, "Subscriber plan is primary.", List.of(), false);
        CalculationResult calculation = new CalculationResult(
                CalculationResult.Status.COMPLETE,
                true,
                new BigDecimal("100.00"),
                new BigDecimal("100.00"),
                planCalculation("80.00"),
                planCalculation("10.00"),
                new BigDecimal("90.00"),
                new BigDecimal("10.00"),
                List.of("A human review is still required.")
        );
        ClaimResultResponse response = service(primary, secondary, decision, calculation).analyze(request());

        assertEquals("REVIEW_REQUIRED", response.status());
        assertTrue(response.reviewRequired());
        assertEquals(new BigDecimal("80.00"), response.primaryPayment());
        assertEquals(new BigDecimal("10.00"), response.secondaryPayment());
        assertEquals(new BigDecimal("10.00"), response.patientResponsibility());
    }

    @Test
    void throwsClaimNotFoundWhenResultIsUnknown() {
        ClaimService claimService = new ClaimService(
                mock(CobService.class),
                mock(CalculationService.class),
                mock(AuthorizationLetterService.class),
                resultRepository()
        );

        assertThrows(ClaimNotFoundException.class, () -> claimService.getResult("CLM-missing"));
    }

    private ClaimService service(
            InsurancePolicy primary,
            InsurancePolicy secondary,
            CobDecision decision,
            CalculationResult calculation
    ) {
        return service(primary, secondary, decision, calculation, request());
    }

    private ClaimService service(
            InsurancePolicy primary,
            InsurancePolicy secondary,
            CobDecision decision,
            CalculationResult calculation,
            AnalyzeClaimRequest claimRequest
    ) {
        CobService cobService = mock(CobService.class);
        CalculationService calculationService = mock(CalculationService.class);
        ClaimResultRepository claimResultRepository = resultRepository();
        when(cobService.determineDecision(claimRequest.patientId())).thenReturn(decision);
        when(calculationService.calculate(claimRequest, decision)).thenReturn(calculation);
        authorizationLetterService = mock(AuthorizationLetterService.class);
        when(authorizationLetterService.generateLetters(anyString())).thenAnswer(invocation ->
                new com.duco.dto.LetterDraftsResponse(
                        invocation.getArgument(0),
                        "DRAFT_NEEDS_INFORMATION",
                        false,
                        List.of("primaryInsurerAdjudication"),
                        List.of()
                )
        );
        return new ClaimService(
                cobService,
                calculationService,
                authorizationLetterService,
                claimResultRepository
        );
    }

    private ClaimResultRepository resultRepository() {
        ClaimResultRepository repository = mock(ClaimResultRepository.class);
        Map<String, StoredClaim> storedClaims = new HashMap<>();
        doAnswer(invocation -> {
            StoredClaim storedClaim = invocation.getArgument(0);
            storedClaims.put(storedClaim.result().claimId(), storedClaim);
            return null;
        }).when(repository).save(any(StoredClaim.class));
        when(repository.findByClaimId(anyString())).thenAnswer(invocation ->
                Optional.ofNullable(storedClaims.get(invocation.getArgument(0)))
        );
        return repository;
    }

    private AnalyzeClaimRequest request() {
        return new AnalyzeClaimRequest(
                "AARAV001",
                "Aarav Sen",
                "SURGERY",
                "Complete ACL tear",
                true,
                LocalDate.parse("2026-04-01"),
                new BigDecimal("100.00"),
                List.of(new AnalyzeClaimRequest.ProcedureRequest(
                        "ACL",
                        "ACL reconstruction",
                        true,
                        new BigDecimal("100.00")
                ))
        );
    }

    private InsurancePolicy policy(String id, String insurer) {
        return new InsurancePolicy(
                id,
                insurer,
                "AARAV001",
                "SUBSCRIBER",
                true,
                true,
                LocalDate.parse("2026-01-01"),
                null,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal("1000000")
        );
    }

    private PlanCalculation planCalculation(String insurerPayment) {
        return new PlanCalculation(
                "policy-id",
                new BigDecimal("100.00"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                new BigDecimal(insurerPayment),
                BigDecimal.ZERO
        );
    }
}
