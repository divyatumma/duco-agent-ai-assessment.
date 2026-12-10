package com.duco.repository;

import com.duco.model.CobRules;
import com.duco.model.InsurancePolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Repository
public class FileDataRepository {

    private static final Set<String> POLICY_HEADERS = Set.of(
            "policyId",
            "insurer",
            "patientId",
            "memberRole",
            "active",
            "eligibilityVerified",
            "effectiveFrom",
            "effectiveTo",
            "deductibleRemaining",
            "coinsuranceRate",
            "copay",
            "remainingPlanLimit"
    );

    private final ResourceLoader resourceLoader;
    private final ObjectMapper objectMapper;
    private final String policiesLocation;
    private final String cobRulesLocation;

    public FileDataRepository(
            ResourceLoader resourceLoader,
            ObjectMapper objectMapper,
            @Value("${duco.data.policies:classpath:data/policies.csv}") String policiesLocation,
            @Value("${duco.data.coverage-rules:classpath:data/coverage_rules.json}") String cobRulesLocation
    ) {
        this.resourceLoader = resourceLoader;
        this.objectMapper = objectMapper;
        this.policiesLocation = policiesLocation;
        this.cobRulesLocation = cobRulesLocation;
    }

    public List<InsurancePolicy> findPolicies() {
        Resource resource = resourceLoader.getResource(policiesLocation);
        if (!resource.exists()) {
            throw new IllegalStateException("Policy data file not found: " + policiesLocation);
        }

        try (Reader reader = new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8);
             CSVParser parser = CSVFormat.DEFAULT.builder()
                     .setHeader()
                     .setSkipHeaderRecord(true)
                     .setTrim(true)
                     .setIgnoreEmptyLines(true)
                     .get()
                     .parse(reader)) {
            validateHeaders(parser.getHeaderMap().keySet());

            List<InsurancePolicy> policies = new ArrayList<>();
            for (CSVRecord record : parser) {
                try {
                    policies.add(toInsurancePolicy(record));
                } catch (IllegalArgumentException exception) {
                    throw new IllegalStateException(
                            "Invalid policy CSV record " + record.getRecordNumber()
                                    + ": " + exception.getMessage(),
                            exception
                    );
                }
            }
            return List.copyOf(policies);
        } catch (IOException exception) {
            throw new UncheckedIOException("Failed to read policy data file: " + policiesLocation, exception);
        }
    }

    public CobRules loadCobRules() {
        Resource resource = resourceLoader.getResource(cobRulesLocation);
        if (!resource.exists()) {
            throw new IllegalStateException("COB rules file not found: " + cobRulesLocation);
        }

        try (InputStream inputStream = resource.getInputStream()) {
            CobRules rules = objectMapper.readValue(inputStream, CobRules.class);
            validateCobRules(rules);
            return rules;
        } catch (IOException exception) {
            throw new UncheckedIOException("Failed to read COB rules file: " + cobRulesLocation, exception);
        }
    }

    private void validateHeaders(Set<String> headers) {
        if (!headers.containsAll(POLICY_HEADERS)) {
            Set<String> missingHeaders = new java.util.HashSet<>(POLICY_HEADERS);
            missingHeaders.removeAll(headers);
            throw new IllegalStateException("Policy CSV is missing required headers: " + missingHeaders);
        }
    }

    private void validateCobRules(CobRules rules) {
        if (rules == null
                || rules.subscriberRole() == null
                || rules.subscriberRole().isBlank()
                || rules.dependentRole() == null
                || rules.dependentRole().isBlank()
                || rules.primaryPlanRule() == null) {
            throw new IllegalStateException("COB rules must define subscriberRole, dependentRole, and primaryPlanRule");
        }
        if (rules.subscriberRole().trim().equalsIgnoreCase(rules.dependentRole().trim())) {
            throw new IllegalStateException("COB subscriberRole and dependentRole must be different");
        }
    }

    private InsurancePolicy toInsurancePolicy(CSVRecord record) {
        return new InsurancePolicy(
                requiredValue(record, "policyId"),
                requiredValue(record, "insurer"),
                requiredValue(record, "patientId"),
                requiredValue(record, "memberRole"),
                parseBoolean(requiredValue(record, "active")),
                parseOptionalBoolean(record, "eligibilityVerified"),
                parseOptionalDate(record, "effectiveFrom"),
                parseOptionalDate(record, "effectiveTo"),
                parseOptionalAmount(record, "deductibleRemaining"),
                parseOptionalCoinsuranceRate(record, "coinsuranceRate"),
                parseOptionalAmount(record, "copay"),
                parseOptionalAmount(record, "remainingPlanLimit"),
                optionalValue(record, "memberId"),
                optionalValue(record, "policyNumber")
        );
    }

    private String optionalValue(CSVRecord record, String column) {
        if (!record.isMapped(column)) {
            return null;
        }
        String value = record.get(column);
        return value.isBlank() ? null : value;
    }

    private String requiredValue(CSVRecord record, String column) {
        String value = record.get(column);
        if (value.isBlank()) {
            throw new IllegalArgumentException("Column '" + column + "' must not be blank");
        }
        return value;
    }

    private boolean parseBoolean(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Column 'active' must be true or false");
        };
    }

    private Boolean parseOptionalBoolean(CSVRecord record, String column) {
        String value = record.get(column);
        if (value.isBlank()) {
            return null;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Column '" + column + "' must be true or false");
        };
    }

    private BigDecimal parseOptionalAmount(CSVRecord record, String column) {
        String value = record.get(column);
        return value.isBlank() ? null : parseNonNegativeAmount(value, column);
    }

    private LocalDate parseOptionalDate(CSVRecord record, String column) {
        String value = record.get(column);
        if (value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException("Column '" + column + "' must use ISO date format", exception);
        }
    }

    private BigDecimal parseOptionalCoinsuranceRate(CSVRecord record, String column) {
        String value = record.get(column);
        if (value.isBlank()) {
            return null;
        }
        BigDecimal rate = parseNonNegativeAmount(value, column);
        if (rate.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("Column '" + column + "' must be between 0 and 1");
        }
        return rate;
    }

    private BigDecimal parseNonNegativeAmount(String value, String column) {
        BigDecimal amount = new BigDecimal(value);
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("Column '" + column + "' must not be negative");
        }
        return amount;
    }

}
