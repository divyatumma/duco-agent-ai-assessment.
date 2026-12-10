package com.duco.controller;

import com.duco.model.InsurancePolicy;
import com.duco.dto.PolicyResponse;
import com.duco.service.PolicyService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(PolicyController.class)
class PolicyControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PolicyService policyService;

    @Test
    void returnsPoliciesForPatient() throws Exception {
        when(policyService.getPolicies("AARAV001")).thenReturn(new PolicyResponse("AARAV001", List.of(
                policy("PLAN-B", "Insurer2", "SUBSCRIBER"),
                policy("PLAN-A", "Insurer1", "DEPENDENT")
        )));

        mockMvc.perform(get("/api/policies/AARAV001").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.patientId").value("AARAV001"))
                .andExpect(jsonPath("$.policies.length()").value(2))
                .andExpect(jsonPath("$.policies[0].insurer").value("Insurer2"))
                .andExpect(jsonPath("$.policies[0].memberRole").value("SUBSCRIBER"))
                .andExpect(jsonPath("$.policies[1].insurer").value("Insurer1"))
                .andExpect(jsonPath("$.policies[1].memberRole").value("DEPENDENT"));

        verify(policyService).getPolicies("AARAV001");
    }

    @Test
    void returnsEmptyPolicyListWhenPatientHasNoPolicies() throws Exception {
        when(policyService.getPolicies("patient-without-policy"))
                .thenReturn(new PolicyResponse("patient-without-policy", List.of()));

        mockMvc.perform(get("/api/policies/patient-without-policy").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.patientId").value("patient-without-policy"))
                .andExpect(jsonPath("$.policies").isEmpty());

        verify(policyService).getPolicies("patient-without-policy");
    }

    private InsurancePolicy policy(String id, String insurer, String role) {
        return new InsurancePolicy(
                id,
                insurer,
                "AARAV001",
                role,
                true,
                true,
                LocalDate.parse("2026-01-01"),
                null,
                BigDecimal.ZERO,
                new BigDecimal("0.20"),
                BigDecimal.ZERO,
                new BigDecimal("1000000")
        );
    }
}
