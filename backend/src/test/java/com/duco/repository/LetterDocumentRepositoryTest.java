package com.duco.repository;

import com.duco.dto.LetterDraftsResponse;
import com.duco.exception.DuplicateLetterFilesException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LetterDocumentRepositoryTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void doesNotOverwriteAnExistingLetter() throws Exception {
        LetterDocumentRepository repository =
                new LetterDocumentRepository(temporaryDirectory.toString());
        LetterDraftsResponse.LetterDocument first = document("Original draft");
        repository.saveAll(List.of(first));

        assertThrows(
                DuplicateLetterFilesException.class,
                () -> repository.saveAll(List.of(document("Replacement draft")))
        );
        assertEquals(
                "Original draft",
                Files.readString(temporaryDirectory.resolve(first.filename()))
        );
    }

    @Test
    void concurrentWritesForTheSameFilenameOnlyAllowOneToSucceed() throws Exception {
        LetterDocumentRepository repository =
                new LetterDocumentRepository(temporaryDirectory.toString());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = executor.submit(() -> saveAfterSignal(repository, start));
            Future<Boolean> second = executor.submit(() -> saveAfterSignal(repository, start));
            start.countDown();

            assertEquals(1, (first.get() ? 1 : 0) + (second.get() ? 1 : 0));
        } finally {
            executor.shutdownNow();
        }
    }

    private boolean saveAfterSignal(
            LetterDocumentRepository repository,
            CountDownLatch start
    ) throws InterruptedException {
        start.await();
        try {
            repository.saveAll(List.of(document("Concurrent draft")));
            return true;
        } catch (DuplicateLetterFilesException exception) {
            return false;
        }
    }

    private LetterDraftsResponse.LetterDocument document(String content) {
        return new LetterDraftsResponse.LetterDocument(
                "CLM001_Insurer_PreAuth.txt",
                "Insurer",
                "Primary",
                "DRAFT_NEEDS_INFORMATION",
                List.of(),
                content
        );
    }
}
