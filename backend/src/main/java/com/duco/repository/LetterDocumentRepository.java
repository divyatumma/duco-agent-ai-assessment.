package com.duco.repository;

import com.duco.dto.LetterDraftsResponse;
import com.duco.exception.DuplicateLetterFilesException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Repository
public class LetterDocumentRepository {

    private static final Pattern SAFE_FILENAME = Pattern.compile("[A-Za-z0-9_-]+\\.txt");

    private final Path lettersDirectory;
    private final Object writeLock = new Object();

    public LetterDocumentRepository(
            @Value("${duco.storage.letters-dir:./runtime-data/letters}") String lettersDirectory
    ) {
        this.lettersDirectory = Path.of(lettersDirectory).toAbsolutePath().normalize();
    }

    public void saveAll(List<LetterDraftsResponse.LetterDocument> documents) {
        synchronized (writeLock) {
            List<Path> temporaryFiles = new ArrayList<>();
            List<Path> createdFiles = new ArrayList<>();
            try {
                Files.createDirectories(lettersDirectory);
                Set<String> filenames = new HashSet<>();
                for (LetterDraftsResponse.LetterDocument document : documents) {
                    if (document.filename() == null
                            || !SAFE_FILENAME.matcher(document.filename()).matches()) {
                        throw new IllegalArgumentException("Invalid letter filename");
                    }
                    if (!filenames.add(document.filename())) {
                        throw new DuplicateLetterFilesException();
                    }
                }

                for (LetterDraftsResponse.LetterDocument document : documents) {
                    Path temporaryFile = Files.createTempFile(
                            lettersDirectory,
                            ".duco-letter-",
                            ".tmp"
                    );
                    temporaryFiles.add(temporaryFile);
                    Files.writeString(
                            temporaryFile,
                            document.content(),
                            StandardCharsets.UTF_8,
                            StandardOpenOption.TRUNCATE_EXISTING
                    );
                }

                for (int index = 0; index < documents.size(); index++) {
                    Path destination = lettersDirectory.resolve(documents.get(index).filename());
                    try {
                        Files.createFile(destination);
                    } catch (FileAlreadyExistsException exception) {
                        throw new DuplicateLetterFilesException();
                    }
                    createdFiles.add(destination);
                }

                for (int index = 0; index < documents.size(); index++) {
                    Path destination = lettersDirectory.resolve(documents.get(index).filename());
                    try {
                        Files.move(
                                temporaryFiles.get(index),
                                destination,
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING
                        );
                    } catch (AtomicMoveNotSupportedException exception) {
                        throw new IOException("Atomic letter-file creation is not supported", exception);
                    }
                }
            } catch (IOException exception) {
                cleanup(temporaryFiles, createdFiles, exception);
                throw new UncheckedIOException("Failed to save authorization letter drafts", exception);
            } catch (RuntimeException exception) {
                cleanup(temporaryFiles, createdFiles, exception);
                throw exception;
            }
        }
    }

    public void deleteAll(List<LetterDraftsResponse.LetterDocument> documents) {
        synchronized (writeLock) {
            for (LetterDraftsResponse.LetterDocument document : documents) {
                try {
                    Files.deleteIfExists(lettersDirectory.resolve(document.filename()));
                } catch (IOException exception) {
                    throw new UncheckedIOException("Failed to remove authorization letter draft", exception);
                }
            }
        }
    }

    private void cleanup(
            List<Path> temporaryFiles,
            List<Path> createdFiles,
            Exception originalException
    ) {
        for (Path path : temporaryFiles) {
            deleteDuringCleanup(path, originalException);
        }
        for (Path path : createdFiles) {
            deleteDuringCleanup(path, originalException);
        }
    }

    private void deleteDuringCleanup(Path path, Exception originalException) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException cleanupException) {
            originalException.addSuppressed(cleanupException);
        }
    }
}
