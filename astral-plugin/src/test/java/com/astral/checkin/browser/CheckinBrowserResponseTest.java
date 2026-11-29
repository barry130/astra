package com.astral.checkin.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.astral.checkin.CheckinBrowserWorkflow;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CheckinBrowserResponseTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant SENT = Instant.parse("2026-11-29T07:30:52Z");
    private static final Instant RECEIVED = SENT.plusSeconds(2);
    private static final Instant START = Instant.parse("2026-11-28T20:00:00Z");
    private static final Instant END = START.plusSeconds(86400);
    private static final CheckinBrowserWorkflow.Completion COMPLETION = CheckinBrowserWorkflow.compile(
                    JSON.readTree(CheckinBrowserFixture.responseWorkflow()), "BROWSER", "BUTTON_REWARD")
            .completion();

    @Test
    void acceptsOnlyTypedBusinessSuccessAndFreshRemoteDateWithinFrozenWindow() {
        var response = new CheckinBrowserResponse(
                200,
                "application/json; charset=utf-8",
                "Sun, 29 Nov 2026 07:30:53 GMT",
                "{\"message\":\"\",\"success\":true}");
        assertEquals(SENT.plusSeconds(1), response.confirm(COMPLETION, START, END, SENT, RECEIVED));
        for (String body : List.of("{}", "{\"success\":false}", "{\"success\":\"true\"}", "{\"success\":1}")) {
            assertThrows(
                    IllegalStateException.class,
                    () -> new CheckinBrowserResponse(200, "application/json", response.date(), body)
                            .confirm(COMPLETION, START, END, SENT, RECEIVED));
        }
        for (String date : List.of("", "invalid", "Sat, 28 Nov 2026 07:30:53 GMT", "Sun, 29 Nov 2026 07:31:53 GMT")) {
            assertThrows(
                    IllegalStateException.class,
                    () -> new CheckinBrowserResponse(200, "application/json", date, response.body())
                            .confirm(COMPLETION, START, END, SENT, RECEIVED));
        }
        assertThrows(
                IllegalStateException.class,
                () -> response.confirm(COMPLETION, END, END.plusSeconds(86400), SENT, RECEIVED));
        assertThrows(
                IllegalStateException.class,
                () -> response.confirm(COMPLETION, START, SENT.plusSeconds(1), SENT, RECEIVED));
    }

    @Test
    void rejectsHtmlLoginRedirectsLargeBodiesAndUnverifiedIdentity() {
        for (var response : List.of(
                new CheckinBrowserResponse(302, "application/json", "", "{\"success\":true}"),
                new CheckinBrowserResponse(200, "text/html", "", "<html>login</html>"),
                new CheckinBrowserResponse(200, "application/json", "", "x".repeat(2097153)),
                new CheckinBrowserResponse(200, "application/json", "", "not json"))) {
            assertThrows(IllegalStateException.class, response::json);
        }
        var identity = CheckinBrowserWorkflow.compile(
                        JSON.readTree(CheckinBrowserFixture.responseWorkflow()), "BROWSER", "BUTTON_REWARD")
                .identity()
                .json();
        assertThrows(
                IllegalStateException.class,
                () -> new CheckinBrowserResponse(
                                200, "application/json", "", "{\"success\":false,\"data\":{\"username\":\"Alice\"}}")
                        .subject(identity));
        assertEquals(
                "Alice",
                new CheckinBrowserResponse(
                                200, "application/json", "", "{\"success\":true,\"data\":{\"username\":\"Alice\"}}")
                        .subject(identity));
    }

    @Test
    void compilerRejectsAmbiguousCompletionUntrackedEffectsAndCredentialHeaders() {
        String content = CheckinBrowserFixture.responseWorkflow();
        for (String invalid : List.of(
                content.replace("\"completion\":", "\"today\":{},\"completion\":"),
                content.replace("\"stepId\":\"sign_in\"", "\"stepId\":\"other\""),
                content.replace("\"successValue\":true", "\"successValue\":null"),
                content.replace("\"New-Api-User\"", "\"Authorization\""),
                content.replace("\"/success\"", "\"/bad~2pointer\""),
                content.replace("\"POST\"", "\"GET\""))) {
            assertThrows(
                    CheckinBrowserWorkflow.Invalid.class,
                    () -> CheckinBrowserWorkflow.compile(JSON.readTree(invalid), "BROWSER", "BUTTON_REWARD"));
        }
    }
}
