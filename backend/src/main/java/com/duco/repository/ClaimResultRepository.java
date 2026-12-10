package com.duco.repository;

import com.duco.dto.AnalyzeClaimRequest;
import com.duco.dto.ClaimResultResponse;
import com.duco.dto.LetterDraftsResponse;
import com.duco.model.CalculationResult;
import com.duco.model.CobDecision;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.regex.Pattern;

@Repository
public class ClaimResultRepository {

    private static final Pattern CLAIM_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");

    private final ObjectMapper objectMapper;
    private final Path resultsDirectory;

    public ClaimResultRepository(
            ObjectMapper objectMapper,
            @Value("${duco.storage.results-dir:./runtime-data/results}") String resultsDirectory
    ) {
        this.objectMapper = objectMapper;
        this.resultsDirectory = Path.of(resultsDirectory).toAbsolutePath().normalize();
    }

    public void save(StoredClaim storedClaim) {
        String claimId = storedClaim.result().claimId();
        if (!isValidClaimId(claimId)) {
            throw new IllegalArgumentException("claimId contains unsupported characters");
        }

        Path destination = resultsDirectory.resolve(claimId + ".json");
        Path temporaryFile = null;
        try {
            Files.createDirectories(resultsDirectory);
            temporaryFile = Files.createTempFile(resultsDirectory, claimId + "-", ".tmp");
            objectMapper.writeValue(temporaryFile.toFile(), storedClaim);
            try {
                Files.move(
                        temporaryFile,
                        destination,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                );
            } catch (AtomicMoveNotSupportedException exception) {
                throw new IOException("Atomic file replacement is not supported", exception);
            }
        } catch (IOException exception) {
            cleanupTemporaryFile(temporaryFile, exception);
            throw new UncheckedIOException("Failed to save claim result '" + claimId + "'", exception);
        }
    }

    public Optional<StoredClaim> findByClaimId(String claimId) {
        if (!isValidClaimId(claimId)) {
            return Optional.empty();
        }

        Path resultFile = resultsDirectory.resolve(claimId + ".json");
        if (!Files.exists(resultFile)) {
            return Optional.empty();
        }

        try {
            return Optional.of(objectMapper.readValue(resultFile.toFile(), StoredClaim.class));
        } catch (IOException exception) {
            throw new UncheckedIOException("Failed to read claim result '" + claimId + "'", exception);
        }
    }

    private boolean isValidClaimId(String claimId) {
        return claimId != null && CLAIM_ID_PATTERN.matcher(claimId).matches();
    }

    private void cleanupTemporaryFile(Path temporaryFile, IOException originalException) {
        if (temporaryFile == null) {
            return;
        }
        try {
            Files.deleteIfExists(temporaryFile);
        } catch (IOException cleanupException) {
            originalException.addSuppressed(cleanupException);
        }
    }

    public record StoredClaim(
            ClaimResultResponse result,
            AnalyzeClaimRequest request,
            CobDecision cobDecision,
            CalculationResult calculation,
            LetterDraftsResponse letters
    ) {
        public StoredClaim(
                ClaimResultResponse result,
                AnalyzeClaimRequest request,
                LetterDraftsResponse letters
        ) {
            this(result, request, null, null, letters);
        }
    }
}
