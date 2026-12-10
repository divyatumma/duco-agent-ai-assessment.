package com.duco.service;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.dto.LetterDraftsResponse;
import com.duco.exception.ClaimNotFoundException;
import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.duco.model.InsurancePolicy;
import com.duco.model.PlanCalculation;
import com.duco.repository.ClaimResultRepository;
import com.duco.repository.ClaimResultRepository.StoredClaim;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class ClaimService {

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private final CobService cobService;
    private final CalculationService calculationService;
    private final AuthorizationLetterService authorizationLetterService;
    private final ClaimResultRepository claimResultRepository;

    public ClaimService(
            CobService cobService,
            CalculationService calculationService,
            AuthorizationLetterService authorizationLetterService,
            ClaimResultRepository claimResultRepository
    ) {
        this.cobService = cobService;
        this.calculationService = calculationService;
        this.authorizationLetterService = authorizationLetterService;
        this.claimResultRepository = claimResultRepository;
    }

    public ClaimResultResponse analyze(AnalyzeClaimRequest request) {
        CobDecision cobDecision = cobService.determineDecision(request.patientId());
        CalculationResult calculation = calculationService.calculate(request, cobDecision);
        boolean calculationComplete = calculation.status() == CalculationResult.Status.COMPLETE;
        boolean reviewRequired = calculation.reviewRequired() || !calculationComplete;
        String status = reviewRequired ? "REVIEW_REQUIRED" : "VALIDATED";

        List<String> explanations = new ArrayList<>();
        if (cobDecision.reason() != null && !cobDecision.reason().isBlank()) {
            explanations.add(cobDecision.reason());
        }
        explanations.addAll(cobDecision.warnings());
        explanations.addAll(calculation.warnings());
        if (calculationComplete && reviewRequired) {
            explanations.add("The calculation completed, but manual review is still required.");
        } else if (calculationComplete) {
            explanations.add("The calculation completed and passed validation.");
        } else {
            explanations.add("The financial determination is incomplete and requires manual review.");
        }

        PlanCalculation primaryCalculation = calculation.primaryPlan();
        PlanCalculation secondaryCalculation = calculation.secondaryPlan();

        ClaimResultResponse response = new ClaimResultResponse(
                "CLM-" + UUID.randomUUID(),
                request.patientId(),
                status,
                reviewRequired,
                insurerName(cobDecision.primaryPlan()),
                insurerName(cobDecision.secondaryPlan()),
                request.claimAmount(),
                calculationComplete && primaryCalculation != null
                        ? primaryCalculation.insurerPayment()
                        : null,
                calculationComplete
                        ? secondaryCalculation == null ? ZERO : secondaryCalculation.insurerPayment()
                        : null,
                calculationComplete ? calculation.outOfPocket() : null,
                explanations
        );
        claimResultRepository.save(new StoredClaim(
                response,
                request,
                cobDecision,
                calculation,
                null
        ));
        return response;
    }

    public Optional<ClaimResultResponse> findByClaimId(String claimId) {
        if (claimId == null || claimId.isBlank()) {
            return Optional.empty();
        }
        return findStoredClaim(claimId).map(StoredClaim::result);
    }

    public ClaimResultResponse getResult(String claimId) {
        return findStoredClaim(claimId)
                .map(StoredClaim::result)
                .orElseThrow(() -> new ClaimNotFoundException(claimId));
    }

    public LetterDraftsResponse generateLetters(String claimId) {
        return authorizationLetterService.generateLetters(claimId);
    }

    private Optional<StoredClaim> findStoredClaim(String claimId) {
        if (claimId == null || claimId.isBlank()) {
            return Optional.empty();
        }
        return claimResultRepository.findByClaimId(claimId);
    }

    private String insurerName(InsurancePolicy policy) {
        return policy == null ? null : policy.insurer();
    }

}
