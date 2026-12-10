package com.duco.service;

import com.duco.dto.PolicyResponse;
import com.duco.model.InsurancePolicy;
import com.duco.repository.FileDataRepository;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class PolicyService {

    private final FileDataRepository fileDataRepository;

    public PolicyService(FileDataRepository fileDataRepository) {
        this.fileDataRepository = fileDataRepository;
    }

    public List<InsurancePolicy> findPoliciesByPatient(String patientId) {
        if (patientId == null || patientId.isBlank()) {
            throw new IllegalArgumentException("patientId must not be blank");
        }

        return fileDataRepository.findPolicies().stream()
                .filter(policy -> policy.patientId().equals(patientId))
                .toList();
    }

    public PolicyResponse getPolicies(String patientId) {
        return new PolicyResponse(patientId, findPoliciesByPatient(patientId));
    }
}
