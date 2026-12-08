package com.astral.server.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RecommendationBearerFilterTest {
    @Test
    void adaptsOnlyRecommendationSubtreeAndKeepsExplicitHostToken() throws Exception {
        for (String path : new String[] {"/api/v1/app/recommend/daily", "/api/v1/app/recommend;x/fm"}) {
            var request = new MockHttpServletRequest("GET", path);
            request.addHeader("Authorization", "Bearer fixture-token");
            new RecommendationBearerFilter().doFilter(request, new MockHttpServletResponse(), (wrapped, response) -> {
                assertEquals("fixture-token", ((HttpServletRequest) wrapped).getHeader("satoken"));
                assertEquals(
                        "fixture-token",
                        ((HttpServletRequest) wrapped).getHeaders("satoken").nextElement());
            });
        }
        var admin = new MockHttpServletRequest("GET", "/api/v1/admin/qt/recommend/overview");
        admin.addHeader("Authorization", "Bearer fixture-token");
        new RecommendationBearerFilter()
                .doFilter(
                        admin,
                        new MockHttpServletResponse(),
                        (wrapped, response) -> assertNull(((HttpServletRequest) wrapped).getHeader("satoken")));
        var explicit = new MockHttpServletRequest("GET", "/api/v1/app/recommend/daily");
        explicit.addHeader("satoken", "existing-token");
        explicit.addHeader("Authorization", "Bearer fixture-token");
        new RecommendationBearerFilter()
                .doFilter(
                        explicit,
                        new MockHttpServletResponse(),
                        (wrapped, response) ->
                                assertEquals("existing-token", ((HttpServletRequest) wrapped).getHeader("satoken")));
    }
}
