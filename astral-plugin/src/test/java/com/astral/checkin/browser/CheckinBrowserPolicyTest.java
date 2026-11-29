package com.astral.checkin.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.checkin.CheckinBrowserWorkflow;
import java.net.InetAddress;
import java.net.URI;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CheckinBrowserPolicyTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void jsonIdentityAndExplicitResponseReceiptCompileWithoutInventedDomFields() {
        var content = JSON.readTree(CheckinBrowserFixture.responseWorkflow());
        assertEquals(
                1,
                CheckinBrowserWorkflow.compile(content, "BROWSER", "BUTTON_REWARD")
                        .steps()
                        .size());
    }

    @Test
    void dnsPolicyRejectsLoopbackPrivateMulticastAndTransitionRanges() throws Exception {
        for (String address : Set.of(
                "127.0.0.1",
                "10.0.0.1",
                "192.168.1.1",
                "172.16.1.1",
                "169.254.169.254",
                "100.64.0.1",
                "198.18.0.1",
                "224.0.0.1",
                "::1",
                "fc00::1",
                "fe80::1",
                "2002:0a00:0001::1",
                "2001:db8::1")) {
            assertFalse(CheckinBrowserGateway.publicAddress(InetAddress.getByName(address)), address);
        }
        assertTrue(CheckinBrowserGateway.publicAddress(InetAddress.getByName("8.8.8.8")));
        assertTrue(CheckinBrowserGateway.publicAddress(InetAddress.getByName("2606:4700:4700::1111")));
    }

    @Test
    void originPolicyRejectsCredentialsAndNonHttpProtocols() {
        assertThrows(
                IllegalArgumentException.class,
                () -> CheckinBrowserGateway.origin(URI.create("https://user:secret@example.com")));
        assertThrows(
                IllegalArgumentException.class, () -> CheckinBrowserGateway.origin(URI.create("file:///etc/passwd")));
        assertEquals("https://example.com", CheckinBrowserGateway.origin(URI.create("https://EXAMPLE.com:443/path")));
    }

    @Test
    void storageStateRejectsUnapprovedOriginsAndScriptLikeExtraFields() {
        assertThrows(
                IllegalArgumentException.class,
                () -> CheckinBrowserCredentials.validateStorage(
                        JSON.valueToTree(java.util.Map.of(
                                "origins",
                                java.util.List.of(java.util.Map.of(
                                        "origin", "https://evil.example", "localStorage", java.util.List.of())))),
                        Set.of("https://site.example")));
        assertThrows(
                IllegalArgumentException.class,
                () -> CheckinBrowserCredentials.validateStorage(
                        JSON.valueToTree(java.util.Map.of("origins", java.util.List.of(), "script", "alert(1)")),
                        Set.of("https://site.example")));
        CheckinBrowserCredentials.validateStorage(
                JSON.valueToTree(java.util.Map.of(
                        "origins",
                        java.util.List.of(java.util.Map.of(
                                "origin",
                                "https://site.example",
                                "localStorage",
                                java.util.List.of(java.util.Map.of("name", "key", "value", "value")))))),
                Set.of("https://site.example"));
    }

    @Test
    void cookieScopeKeepsSameNameDifferentPathsAndHostOnlySemantics() {
        var cookies = CheckinBrowserCredentials.cookies(
                JSON.valueToTree(java.util.List.of(
                        java.util.Map.of(
                                "name", "sid", "value", "a", "domain", "site.example", "path", "/", "hostOnly", true),
                        java.util.Map.of(
                                "name",
                                "sid",
                                "value",
                                "b",
                                "domain",
                                "site.example",
                                "path",
                                "/account",
                                "hostOnly",
                                false))),
                "https://site.example",
                Set.of("https://site.example"));
        assertEquals(2, cookies.size());
        assertEquals("site.example", cookies.get(0).domain);
        assertEquals(".site.example", cookies.get(1).domain);
        assertThrows(
                IllegalArgumentException.class,
                () -> CheckinBrowserCredentials.cookies(
                        JSON.valueToTree(java.util.List.of(
                                java.util.Map.of("name", "sid", "value", "s", "domain", "evil.example", "path", "/"))),
                        "https://site.example",
                        Set.of("https://site.example")));
    }

    @Test
    void compilerRejectsBrowserWorkflowDisguisedAsHttpAndEffectSkippingBranches() throws Exception {
        try (var fixture = new CheckinBrowserFixture(java.time.LocalDate.of(2026, 11, 20))) {
            var content = JSON.readTree(fixture.workflow(5000));
            assertEquals(
                    3,
                    CheckinBrowserWorkflow.compile(content, "BROWSER", "BUTTON_REWARD")
                            .steps()
                            .size());
            assertThrows(
                    CheckinBrowserWorkflow.Invalid.class,
                    () -> CheckinBrowserWorkflow.compile(content, "HTTP", "BUTTON_REWARD"));
            var changed = JSON.readTree(fixture.workflow(5000).replace("NON_IDEMPOTENT_WRITE", "READ_ONLY"));
            assertThrows(
                    CheckinBrowserWorkflow.Invalid.class,
                    () -> CheckinBrowserWorkflow.compile(changed, "BROWSER", "BUTTON_REWARD"));
            var bypass = (tools.jackson.databind.node.ObjectNode) content.deepCopy();
            var branch = JSON.valueToTree(java.util.Map.of(
                    "id",
                    "choose",
                    "name",
                    "Choose",
                    "type",
                    "BRANCH",
                    "effect",
                    "READ_ONLY",
                    "timeoutMs",
                    5000,
                    "onFailure",
                    "ABORT",
                    "variable",
                    "subject",
                    "operator",
                    "EXISTS",
                    "thenStep",
                    "form",
                    "elseStep",
                    "verify"));
            ((tools.jackson.databind.node.ArrayNode) bypass.path("steps")).insert(0, branch);
            var rejected = assertThrows(
                    CheckinBrowserWorkflow.Invalid.class,
                    () -> CheckinBrowserWorkflow.compile(bypass, "BROWSER", "BUTTON_REWARD"));
            assertEquals("BRANCH_SKIPS_REQUIRED_EFFECT", rejected.code());
        }
    }
}
