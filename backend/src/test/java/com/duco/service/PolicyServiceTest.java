package com.duco.service;

import com.duco.dto.PolicyResponse;
import com.duco.model.InsurancePolicy;
import com.duco.repository.FileDataRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PolicyServiceTest {

    @Test
    void returnsOnlyPoliciesForRequestedPatient() {
        FileDataRepository repository = mock(FileDataRepository.class);
        InsurancePolicy priyaPolicy = policy("plan-a", "priya");
        InsurancePolicy aaravPolicy = policy("plan-b", "aarav");
        when(repository.findPolicies()).thenReturn(List.of(priyaPolicy, aaravPolicy));
        PolicyService service = new PolicyService(repository);

        assertEquals(List.of(priyaPolicy), service.findPoliciesByPatient("priya"));
    }

    @Test
    void returnsTypedPolicyResponseForPatient() {
        FileDataRepository repository = mock(FileDataRepository.class);
        InsurancePolicy policy = policy("plan-a", "priya");
        when(repository.findPolicies()).thenReturn(List.of(policy));
        PolicyService service = new PolicyService(repository);

        assertEquals(new PolicyResponse("priya", List.of(policy)), service.getPolicies("priya"));
    }

    @Test
    void rejectsBlankPatientId() {
        PolicyService service = new PolicyService(mock(FileDataRepository.class));

        assertThrows(IllegalArgumentException.class, () -> service.findPoliciesByPatient(" "));
    }

    private InsurancePolicy policy(String policyId, String patientId) {
        return new InsurancePolicy(
                policyId,
                "Insurer",
                patientId,
                "primary",
                true,
                true,
                LocalDate.parse("2025-01-01"),
                LocalDate.parse("2027-12-31"),
                BigDecimal.ZERO,
                new BigDecimal("0.2"),
                BigDecimal.ZERO,
                new BigDecimal("100000")
        );
    }
}
