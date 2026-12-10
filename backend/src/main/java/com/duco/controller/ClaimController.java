package com.duco.controller;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.dto.LetterDraftsResponse;
import com.duco.service.ClaimService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/claims")
public class ClaimController {

    private final ClaimService claimService;

    public ClaimController(ClaimService claimService) {
        this.claimService = claimService;
    }

    @PostMapping("/analyze")
    public ResponseEntity<ClaimResultResponse> analyze(
            @Valid @RequestBody AnalyzeClaimRequest request
    ) {
        ClaimResultResponse result = claimService.analyze(request);
        return ResponseEntity.ok(result);
    }

    @GetMapping("/{claimId}/result")
    public ResponseEntity<ClaimResultResponse> getResult(@PathVariable String claimId) {
        return ResponseEntity.ok(claimService.getResult(claimId));
    }

    @PostMapping("/{claimId}/letters")
    public ResponseEntity<LetterDraftsResponse> generateLetters(@PathVariable String claimId) {
        return ResponseEntity.ok(claimService.generateLetters(claimId));
    }
}
