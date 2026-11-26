package com.resolvedesk.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Any web page open in the user's browser could otherwise try to reach the API, even with sign-in.
 * The Host check stops DNS rebinding, the Origin check stops cross-site POSTs, and the CSP stops a
 * prompt-injected answer from leaking document text through something like a remote image URL.
 */
@Component
@org.springframework.core.annotation.Order(1)
public class LocalOnlyFilter extends OncePerRequestFilter {
    private static final String APP_CSP = "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
            + "connect-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'";

    private final Set<String> allowedHosts;

    public LocalOnlyFilter(@Value("${resolvedesk.allowed-hosts}") String allowedHosts) {
        this.allowedHosts = Arrays.stream(allowedHosts.split(","))
                .map(h -> h.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (!allowedHosts.contains(req.getServerName().toLowerCase(Locale.ROOT))) {
            res.sendError(HttpServletResponse.SC_FORBIDDEN, "Host not allowed");
            return;
        }
        String origin = req.getHeader("Origin");
        if (origin != null && !sameHost(origin, req)) {
            res.sendError(HttpServletResponse.SC_FORBIDDEN, "Cross-origin request refused");
            return;
        }
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("Referrer-Policy", "no-referrer");
        // The raw document endpoint sets its own policy, per file type.
        if (!req.getRequestURI().endsWith("/raw")) {
            res.setHeader("Content-Security-Policy", APP_CSP);
        }
        chain.doFilter(req, res);
    }

    private static boolean sameHost(String origin, HttpServletRequest req) {
        try {
            URI uri = URI.create(origin);
            return req.getServerName().equalsIgnoreCase(uri.getHost()) && req.getServerPort() == effectivePort(uri);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equals(uri.getScheme()) ? 443 : 80;
    }
}
