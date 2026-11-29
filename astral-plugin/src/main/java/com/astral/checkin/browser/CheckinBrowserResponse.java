package com.astral.checkin.browser;

import com.astral.checkin.CheckinBrowserWorkflow;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public record CheckinBrowserResponse(int status, String contentType, String date, String body) {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public JsonNode json() {
        if (status != 200
                || contentType == null
                || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].strip())
                || body == null
                || body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > CheckinBrowserWorkflow.MAX_RESPONSE_BYTES)
            throw new IllegalStateException("BROWSER_JSON_RESPONSE_REQUIRED");
        try {
            return JSON.readTree(body);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("BROWSER_JSON_RESPONSE_INVALID");
        }
    }

    public String subject(CheckinBrowserWorkflow.JsonIdentity identity) {
        JsonNode payload = json();
        JsonNode subject = payload.at(identity.subjectPointer());
        if (!identity.successValue().equals(payload.at(identity.successPointer()))
                || !subject.isString()
                || subject.asString().isBlank()
                || subject.asString().length() > 512)
            throw new IllegalStateException("BROWSER_IDENTITY_RESPONSE_INVALID");
        return subject.asString();
    }

    public Instant confirm(
            CheckinBrowserWorkflow.Completion completion, Instant start, Instant end, Instant sent, Instant received) {
        if (!completion.successValue().equals(json().at(completion.successPointer())))
            throw new IllegalStateException("BROWSER_RESPONSE_NOT_SUCCESSFUL");
        Instant remote;
        try {
            remote = ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant();
        } catch (RuntimeException failure) {
            throw new IllegalStateException("BROWSER_RESPONSE_DATE_REQUIRED");
        }
        if (!start.isBefore(end)
                || remote.isBefore(start)
                || !remote.isBefore(end)
                || remote.isBefore(sent.minusSeconds(5))
                || remote.isAfter(received.plusSeconds(5))
                || received.isBefore(sent)
                || Duration.between(sent, received).toMinutes() > 1)
            throw new IllegalStateException("BROWSER_RESPONSE_DATE_MISMATCH");
        return remote;
    }
}
