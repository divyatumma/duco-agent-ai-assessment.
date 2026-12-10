package com.duco.service;

import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

@Service
public class LetterService {

    private static final Pattern UNRESOLVED_PLACEHOLDER =
            Pattern.compile("\\{\\{[^}]+}}");

    private final ResourceLoader resourceLoader;

    public LetterService(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    public String renderTemplate(String templateLocation, Map<String, String> values) {
        Resource template = resourceLoader.getResource(templateLocation);
        try (var input = template.getInputStream()) {
            String rendered = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            for (Map.Entry<String, String> value : values.entrySet()) {
                rendered = rendered.replace(
                        "{{" + value.getKey() + "}}",
                        value.getValue()
                );
            }
            if (UNRESOLVED_PLACEHOLDER.matcher(rendered).find()) {
                throw new IllegalStateException("Letter template contains an unresolved placeholder");
            }
            return rendered;
        } catch (IOException exception) {
            throw new UncheckedIOException(
                    "Failed to read authorization letter template",
                    exception
            );
        }
    }
}
