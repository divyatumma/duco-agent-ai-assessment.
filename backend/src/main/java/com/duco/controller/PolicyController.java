package com.duco.controller;

import com.duco.dto.PolicyResponse;
import com.duco.service.PolicyService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/policies")
public class PolicyController {

    private final PolicyService policyService;

    public PolicyController(PolicyService policyService) {
        this.policyService = policyService;
    }

    @GetMapping("/{patientId}")
    public ResponseEntity<PolicyResponse> getPolicies(@PathVariable String patientId) {
        return ResponseEntity.ok(policyService.getPolicies(patientId));
    }
}
