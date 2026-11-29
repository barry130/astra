package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CheckinWorkflowCompilerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void compilesBoundedHttpButtonWorkflowAndKeepsRequiredActionEvidence() {
        JsonNode workflow = JSON.readTree("""
                {"schemaVersion":1,
                 "identity":{"path":"/profile/me","subjectPointer":"/subject"},
                 "today":{"path":"/checkin/today","subjectPointer":"/subject",
                          "datePointer":"/date","donePointer":"/done"},
                 "steps":[{"id":"submit","name":"Submit checkin","type":"REQUEST","timeoutMs":8000,
                           "effect":"NON_IDEMPOTENT_WRITE","onFailure":"ABORT","method":"POST",
                           "url":"/api/checkin","role":"ACTION","resultPointer":"/ok","resultValue":true}]}
                """);

        var compiled = CheckinWorkflow.compile(workflow, "HTTP", "BUTTON_REWARD");

        assertThat(compiled.identity().path()).isEqualTo("/profile/me");
        assertThat(compiled.today().done().toString()).isEqualTo("/done");
        assertThat(compiled.steps()).hasSize(1);
        assertThat(compiled.steps().getFirst().effect().name()).isEqualTo("NON_IDEMPOTENT_WRITE");
    }

    @Test
    void rejectsHttpClickAndDoesNotTreatStatusAsSuccessEvidence() {
        JsonNode click = JSON.readTree("""
                {"schemaVersion":1,
                 "identity":{"path":"/me","subjectPointer":"/subject"},
                 "today":{"path":"/today","subjectPointer":"/subject","datePointer":"/date","donePointer":"/done"},
                 "steps":[{"id":"click","name":"Click","type":"CLICK","timeoutMs":1000,
                           "effect":"NON_IDEMPOTENT_WRITE","onFailure":"ABORT"}]}
                """);
        assertThatThrownBy(() -> CheckinWorkflow.compile(click, "HTTP", "BUTTON_REWARD"))
                .isInstanceOf(CheckinWorkflow.Invalid.class)
                .hasMessageContaining("UNSUPPORTED_STEP");

        JsonNode statusOnly = JSON.readTree("""
                {"schemaVersion":1,
                 "identity":{"path":"/me","subjectPointer":"/subject"},
                 "today":{"path":"/today","subjectPointer":"/subject","datePointer":"/date","donePointer":"/done"},
                 "steps":[{"id":"submit","name":"Submit","type":"REQUEST","timeoutMs":1000,
                           "effect":"NON_IDEMPOTENT_WRITE","onFailure":"ABORT","method":"POST",
                           "url":"/checkin","role":"ACTION"}]}
                """);
        assertThatThrownBy(() -> CheckinWorkflow.compile(statusOnly, "HTTP", "BUTTON_REWARD"))
                .isInstanceOf(CheckinWorkflow.Invalid.class)
                .hasMessageContaining("resultPointer");
    }

    @Test
    void rejectsUnknownTargetFieldsAndUnauthorizedCookieHeaders() {
        JsonNode external = JSON.readTree("""
                {"schemaVersion":1,
                 "identity":{"path":"//127.0.0.1/admin","subjectPointer":"/subject"},
                 "today":{"path":"/today","subjectPointer":"/subject","datePointer":"/date","donePointer":"/done"},
                 "steps":[{"id":"submit","name":"Submit","type":"REQUEST","timeoutMs":1000,
                           "effect":"NON_IDEMPOTENT_WRITE","onFailure":"ABORT","method":"POST",
                           "url":"/checkin","role":"ACTION","resultPointer":"/ok","resultValue":true,
                           "headers":{"Cookie":"sid=secret"}}]}
                """);
        assertThatThrownBy(() -> CheckinWorkflow.compile(external, "HTTP", "BUTTON_REWARD"))
                .isInstanceOf(CheckinWorkflow.Invalid.class);
    }

    @Test
    void rejectsBrowserExecutorUntilIsolatedWorkerIsRegistered() {
        assertThatThrownBy(() -> CheckinWorkflow.compile(JSON.readTree("{}"), "BROWSER", "BUTTON_REWARD"))
                .isInstanceOf(CheckinWorkflow.Invalid.class)
                .hasMessageContaining("EXECUTOR_UNAVAILABLE");
    }
}
