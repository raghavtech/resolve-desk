package com.resolvedesk.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Caching for the web app's files. The page itself and the theme script are checked on every load, so a new version
 * shows after a reload instead of a browser reusing the old one. The scripts and styles have a content hash in their
 * names, so they can be kept for a year: a new build has new names.
 */
@Component
public class StaticCacheFilter extends OncePerRequestFilter {
    private static final Pattern HASHED = Pattern.compile("/(main|polyfills|styles|chunk)-[A-Z0-9]{8,}\\.(js|css)");

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String path = req.getRequestURI();
        if (path.equals("/") || path.equals("/index.html") || path.equals("/theme.js")) {
            res.setHeader("Cache-Control", "no-cache");
        } else if (HASHED.matcher(path).matches()) {
            res.setHeader("Cache-Control", "public, max-age=31536000, immutable");
        }
        chain.doFilter(req, res);
    }
}
