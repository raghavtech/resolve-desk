package com.resolvedesk.auth;

import com.resolvedesk.org.Person;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Every API call needs a session, except signing in and the status check the start script uses. Each path needs a
 * minimum role; employees are further limited to their own tickets by the controllers.
 */
@Component
@Order(2)
public class AuthFilter extends OncePerRequestFilter {
    public static final String USER = "resolvedesk.user";

    private static final Pattern TICKET = Pattern.compile("/api/tickets/[A-Za-z0-9_-]+");
    private static final Pattern EMPLOYEE_TICKET_ACTION =
            Pattern.compile("/api/tickets/[A-Za-z0-9_-]+/(journal|agent|comments|confirm|reopen|close|attachments)");
    /** A file on a ticket; the controller still checks the person may see that ticket. */
    /** Anyone signed in sees colleagues' profile photos, as on any intranet. */
    private static final Pattern AVATAR = Pattern.compile("/api/people/[A-Za-z0-9_-]+/avatar");
    private static final Pattern TICKET_FILE = Pattern.compile("/api/tickets/[A-Za-z0-9_-]+/attachments/[0-9a-f]{24}");

    /** The least role a request needs, or null when it needs no sign-in at all. */
    static Person.Role required(String method, String path) {
        if (!path.startsWith("/api/")) {
            return null;
        }
        if (path.equals("/api/auth/login") || path.equals("/api/auth/demo-accounts")
                || (path.equals("/api/status") && method.equals("GET"))) {
            return null;
        }
        if (path.startsWith("/api/auth/") || path.startsWith("/api/me/") || path.equals("/api/me")
                || path.equals("/api/calls") || path.startsWith("/api/calls/")) {
            return Person.Role.EMPLOYEE;
        }
        if (path.equals("/api/tickets")) {
            return method.equals("DELETE") ? Person.Role.ADMIN : Person.Role.EMPLOYEE;
        }
        if (path.equals("/api/tickets/triage") || path.equals("/api/tickets/similar")) {
            return Person.Role.EMPLOYEE;
        }
        if (path.startsWith("/api/tickets/import")) {
            return Person.Role.ADMIN;
        }
        if (method.equals("GET") && TICKET.matcher(path).matches()) {
            return Person.Role.EMPLOYEE;
        }
        if (method.equals("GET") && AVATAR.matcher(path).matches()) {
            return Person.Role.EMPLOYEE;
        }
        if (method.equals("GET") && TICKET_FILE.matcher(path).matches()) {
            return Person.Role.EMPLOYEE;
        }
        if (EMPLOYEE_TICKET_ACTION.matcher(path).matches()) {
            return Person.Role.EMPLOYEE;
        }
        if ((path.startsWith("/api/org/people") || path.startsWith("/api/org/groups")) && !method.equals("GET")) {
            return Person.Role.ADMIN;
        }
        if (path.startsWith("/api/tickets") || path.startsWith("/api/agent") || path.startsWith("/api/org")
                || path.startsWith("/api/dashboard")) {
            return Person.Role.AGENT;
        }
        if (path.startsWith("/api/playbooks")) {
            return method.equals("DELETE") && path.equals("/api/playbooks") ? Person.Role.ADMIN : Person.Role.AGENT;
        }
        if (path.startsWith("/api/changes")) {
            return method.equals("GET") ? Person.Role.AGENT : Person.Role.ADMIN;
        }
        if (path.startsWith("/api/kb")) {
            return path.startsWith("/api/kb/import") || method.equals("DELETE") && path.equals("/api/kb")
                    ? Person.Role.ADMIN : Person.Role.AGENT;
        }
        // Documents, ingest, settings and the reranker.
        return Person.Role.ADMIN;
    }

    static boolean allowed(Person p, Person.Role needed) {
        return switch (needed) {
            case EMPLOYEE -> true;
            case AGENT -> p.role() == Person.Role.AGENT || p.role() == Person.Role.ADMIN;
            case ADMIN -> p.role() == Person.Role.ADMIN;
            case AI -> false;
        };
    }

    private final Sessions sessions;

    public AuthFilter(Sessions sessions) {
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String path = req.getRequestURI().substring(req.getContextPath().length());
        Person.Role needed = required(req.getMethod(), path);
        Person p = sessions.get(token(req));
        if (p != null) {
            req.setAttribute(USER, p);
        }
        if (needed != null) {
            if (p == null) {
                json(res, HttpServletResponse.SC_UNAUTHORIZED, "Please sign in.");
                return;
            }
            if (!allowed(p, needed)) {
                json(res, HttpServletResponse.SC_FORBIDDEN, "Your role can't do that.");
                return;
            }
        }
        chain.doFilter(req, res);
    }

    static String token(HttpServletRequest req) {
        if (req.getCookies() == null) {
            return null;
        }
        for (Cookie c : req.getCookies()) {
            if (Sessions.COOKIE.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    private static void json(HttpServletResponse res, int status, String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"" + message.replace("\"", "'") + "\"}");
    }
}
