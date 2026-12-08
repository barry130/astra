package com.astral.server.filter;

import com.astral.server.interceptor.RequestPathSupport;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Adapt the v2 recommendation Bearer contract to the host's satoken header before MVC/auth/AOP. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class RecommendationBearerFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = RequestPathSupport.normalize(
                request.getRequestURI().substring(request.getContextPath().length()));
        String authorization = request.getHeader("Authorization");
        if (!RequestPathSupport.under(path, "/api/v1/app/recommend")
                || request.getHeader("satoken") != null
                || authorization == null
                || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            chain.doFilter(request, response);
            return;
        }
        String token = authorization.substring(7).trim();
        chain.doFilter(
                new HttpServletRequestWrapper(request) {
                    @Override
                    public String getHeader(String name) {
                        return "satoken".equalsIgnoreCase(name) ? token : super.getHeader(name);
                    }

                    @Override
                    public Enumeration<String> getHeaders(String name) {
                        return "satoken".equalsIgnoreCase(name)
                                ? Collections.enumeration(java.util.List.of(token))
                                : super.getHeaders(name);
                    }

                    @Override
                    public Enumeration<String> getHeaderNames() {
                        var names = new LinkedHashSet<>(Collections.list(super.getHeaderNames()));
                        names.add("satoken");
                        return Collections.enumeration(names);
                    }
                },
                response);
    }
}
