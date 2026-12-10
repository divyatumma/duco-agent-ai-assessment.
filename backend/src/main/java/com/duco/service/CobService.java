package com.duco.service;

import com.duco.dto.CobResultResponse;
import com.duco.model.CobDecision;
import com.duco.model.CobRules;
import com.duco.model.InsurancePolicy;
import com.duco.repository.FileDataRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Service
public class CobService {

    private final FileDataRepository fileDataRepository;

    public CobService(FileDataRepository fileDataRepository) {
        this.fileDataRepository = fileDataRepository;
    }

    public CobResultResponse determine(String patientId) {
        CobDecision decision = determineDecision(patientId);
        return new CobResultResponse(
                patientId,
                decision.primaryPlan(),
                decision.secondaryPlan(),
                decision.reason(),
                decision.warnings(),
                decision.manualReviewRequired()
        );
    }

    CobDecision determineDecision(String patientId) {
        if (patientId == null || patientId.isBlank()) {
            throw new IllegalArgumentException("patientId must not be blank");
        }
        return determinePrimaryPlan(patientId, fileDataRepository.findPolicies());
    }

    public CobDecision determinePrimaryPlan(String patientId, List<InsurancePolicy> policies) {
        if (patientId == null || patientId.isBlank()) {
            throw new IllegalArgumentException("patientId must not be blank");
        }
        if (policies == null) {
            return manualReview("Policy data was not supplied.", List.of());
        }
        if (policies.stream().anyMatch(Objects::isNull)) {
            return manualReview("Policy data contains an empty policy record.", List.of());
        }

        List<InsurancePolicy> patientPolicies = policies.stream()
                .filter(policy -> patientId.equals(policy.patientId()))
                .toList();
        if (patientPolicies.isEmpty()) {
            return manualReview("No policy records were found for patient '" + patientId + "'.", List.of());
        }

        List<String> warnings = new ArrayList<>();
        if (patientPolicies.stream().anyMatch(policy -> policy.active() == null)) {
            warnings.add("Active status is missing or unverified for one or more policies.");
            return manualReview("Coverage status is not confirmed for all policy records.", warnings);
        }

        List<InsurancePolicy> activePolicies = patientPolicies.stream()
                .filter(policy -> Boolean.TRUE.equals(policy.active()))
                .toList();
        if (activePolicies.size() < patientPolicies.size()) {
            warnings.add("Inactive policies were excluded from COB determination.");
        }
        if (activePolicies.isEmpty()) {
            return manualReview("No active coverage was found for patient '" + patientId + "'.", warnings);
        }
        if (activePolicies.size() == 1) {
            warnings.add("Only one active policy was found; no secondary plan is available.");
            return new CobDecision(
                    activePolicies.get(0),
                    null,
                    "The only active policy is the primary plan because no other active coverage was found.",
                    warnings,
                    false
            );
        }
        if (activePolicies.size() != 2) {
            return manualReview(
                    "More than two active policies were found; the configured rule cannot reliably order them.",
                    warnings
            );
        }

        CobRules rules = fileDataRepository.loadCobRules();
        InsurancePolicy subscriberPolicy = null;
        InsurancePolicy dependentPolicy = null;
        for (InsurancePolicy policy : activePolicies) {
            if (hasRole(policy, rules.subscriberRole())) {
                if (subscriberPolicy != null) {
                    return manualReview("Multiple active policies identify the patient as the subscriber.", warnings);
                }
                subscriberPolicy = policy;
            } else if (hasRole(policy, rules.dependentRole())) {
                if (dependentPolicy != null) {
                    return manualReview("Multiple active policies identify the patient as a dependent.", warnings);
                }
                dependentPolicy = policy;
            } else {
                return manualReview(
                        "The member role '" + policy.memberRole() + "' is not covered by the configured COB rules.",
                        warnings
                );
            }
        }

        if (subscriberPolicy == null || dependentPolicy == null) {
            return manualReview(
                    "The active policies do not contain one subscriber plan and one dependent plan.",
                    warnings
            );
        }

        boolean subscriberIsPrimary =
                rules.primaryPlanRule() == CobRules.PrimaryPlanRule.SUBSCRIBER_PRIMARY;
        InsurancePolicy primaryPolicy = subscriberIsPrimary ? subscriberPolicy : dependentPolicy;
        InsurancePolicy secondaryPolicy = subscriberIsPrimary ? dependentPolicy : subscriberPolicy;
        String primaryRole = subscriberIsPrimary ? rules.subscriberRole() : rules.dependentRole();
        String assumptionLabel = rules.assumptionLabel() == null || rules.assumptionLabel().isBlank()
                ? ""
                : rules.assumptionLabel().trim() + " ";
        String reason = assumptionLabel + "Configured rule " + rules.primaryPlanRule()
                + " identifies policy '" + primaryPolicy.policyId()
                + "' as primary because the patient is enrolled as the " + primaryRole + ".";

        return new CobDecision(primaryPolicy, secondaryPolicy, reason, warnings, false);
    }

    private boolean hasRole(InsurancePolicy policy, String configuredRole) {
        return policy.memberRole() != null
                && policy.memberRole().trim().equalsIgnoreCase(configuredRole.trim());
    }

    private CobDecision manualReview(String reason, List<String> warnings) {
        return new CobDecision(null, null, reason, warnings, true);
    }
}
