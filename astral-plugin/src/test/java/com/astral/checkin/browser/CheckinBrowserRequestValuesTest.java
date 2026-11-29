package com.astral.checkin.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class CheckinBrowserRequestValuesTest {
    @Test
    void jsonStringInterpolationCannotInjectAnotherProperty() {
        String injected = "Alice\",\"admin\":true,\"other\":\"";
        String body = CheckinBrowserRequestValues.body(
                "{\"name\":\"${name}\",\"nested\":[\"${name}\"]}",
                Map.of("Content-Type", "application/json"),
                Map.of("name", injected)::get);
        var json = JsonMapper.builder().build().readTree(body);
        assertEquals(2, json.size());
        assertEquals(injected, json.path("name").asString());
        assertEquals(injected, json.path("nested").get(0).asString());
    }

    @Test
    void formInterpolationKeepsAmpersandsEqualsAndUnicodeInsideOneValue() {
        String body = CheckinBrowserRequestValues.body(
                "name=${name}&fixed=1",
                Map.of("content-type", "application/x-www-form-urlencoded; charset=UTF-8"),
                Map.of("name", "A&B=中 +")::get);
        assertEquals("name=A%26B%3D%E4%B8%AD+%2B&fixed=1", body);
    }

    @Test
    void headerInjectionAndUnspecifiedStructuredEncodingAreRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> CheckinBrowserRequestValues.header(
                        "${token}", Map.of("token", "ok\r\nAuthorization: injected")::get));
        assertThrows(
                IllegalArgumentException.class,
                () -> CheckinBrowserRequestValues.body("value=${value}", Map.of(), Map.of("value", "secret")::get));
        assertThrows(
                RuntimeException.class,
                () -> CheckinBrowserRequestValues.body(
                        "{\"value\":${value}}",
                        Map.of("Content-Type", "application/json"),
                        Map.of("value", "1,\"admin\":true")::get));
    }
}
