package com.duco.repository;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.dto.LetterDraftsResponse;
import com.duco.repository.ClaimResultRepository.StoredClaim;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ClaimResultRepositoryTest {

    @TempDir
    Path resultsDirectory;

    @Test
    void savesClaimAndGeneratedLettersAsJsonAndReloadsThem() throws Exception {
        ClaimResultRepository repository = repository();
        ClaimResultResponse result = new ClaimResultResponse(
                "CLM-test",
                "AARAV001",
                "VALIDATED",
                false,
                "Insurer2",
                "Insurer1",
                new BigDecimal("100.00"),
                new BigDecimal("80.00"),
                new BigDecimal("10.00"),
                new BigDecimal("10.00"),
                List.of("Calculation completed.")
        );
        AnalyzeClaimRequest request = request();

        repository.save(new StoredClaim(result, request, null));
        LetterDraftsResponse letters = new LetterDraftsResponse(
                "CLM-test",
                "DRAFT_NEEDS_INFORMATION",
                false,
                List.of("requestedAmount"),
                List.of(
                        new LetterDraftsResponse.LetterDocument(
                                "CLM-test_Insurer2_PreAuth.txt",
                                "Insurer2",
                                "Primary",
                                "DRAFT_NEEDS_INFORMATION",
                                List.of("requestedAmount"),
                                "Primary draft"
                        ),
                        new LetterDraftsResponse.LetterDocument(
                                "CLM-test_Insurer1_PreAuth.txt",
                                "Insurer1",
                                "Secondary",
                                "DRAFT_NEEDS_INFORMATION",
                                List.of("requestedAmount"),
                                "Secondary draft"
                        )
                )
        );
        repository.save(new StoredClaim(result, request, letters));

        assertEquals(
                new StoredClaim(result, request, letters),
                repository.findByClaimId("CLM-test").orElseThrow()
        );
        try (var files = Files.list(resultsDirectory)) {
            assertEquals(List.of("CLM-test.json"), files
                    .map(path -> path.getFileName().toString())
                    .toList());
        }
    }

    @Test
    void returnsEmptyForUnknownOrUnsafeClaimIds() {
        ClaimResultRepository repository = repository();

        assertFalse(repository.findByClaimId("CLM-missing").isPresent());
        assertFalse(repository.findByClaimId("../outside").isPresent());
    }

    private ClaimResultRepository repository() {
        return new ClaimResultRepository(
                new ObjectMapper().findAndRegisterModules(),
                resultsDirectory.toString()
        );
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
}
