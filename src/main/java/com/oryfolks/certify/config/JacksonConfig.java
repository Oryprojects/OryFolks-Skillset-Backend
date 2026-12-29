package com.oryfolks.certify.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.format.DateTimeFormatter;

/**
 * Jackson configuration to ensure LocalDateTime fields are serialized
 * as ISO-8601 UTC strings (e.g. "2024-10-09T08:30:00Z") so the frontend
 * JavaScript correctly interprets them as UTC — preventing timezone offset bugs.
 */
@Configuration
public class JacksonConfig {

    // Output format: 2024-10-09T08:30:00Z  (always UTC, no offset)
    public static final DateTimeFormatter ISO_UTC_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");

    /**
     * Formats a UTC {@link LocalDateTime} as an ISO-8601 UTC string with trailing 'Z'.
     */
    public static String formatUtc(java.time.LocalDateTime dateTime) {
        if (dateTime == null) {
            return null;
        }
        return dateTime.format(ISO_UTC_FORMATTER);
    }

    @Bean
    @Primary
    public ObjectMapper objectMapper() {
        JavaTimeModule javaTimeModule = new JavaTimeModule();
        // Serialize LocalDateTime as "2024-10-09T08:30:00Z"
        javaTimeModule.addSerializer(
                java.time.LocalDateTime.class,
                new LocalDateTimeSerializer(ISO_UTC_FORMATTER)
        );
        return new ObjectMapper()
                .registerModule(javaTimeModule)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }
}
