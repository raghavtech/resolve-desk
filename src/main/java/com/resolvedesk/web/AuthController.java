package com.resolvedesk.web;

import com.resolvedesk.auth.CurrentUser;
import com.resolvedesk.auth.Sessions;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final Sessions sessions;
    private final Directory directory;

    private final com.resolvedesk.org.AvatarStore avatars;

    public AuthController(Sessions sessions, Directory directory, com.resolvedesk.org.AvatarStore avatars) {
        this.sessions = sessions;
        this.directory = directory;
        this.avatars = avatars;
    }

    public record Login(String username, String password) {}

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody Login req) {
        String token = sessions.login(req.username(), req.password());
        ResponseCookie cookie = ResponseCookie.from(Sessions.COOKIE, token)
                .httpOnly(true).sameSite("Strict").path("/").build();
        Person p = directory.byUsername(req.username());
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(me(p));
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Boolean>> logout(HttpServletRequest req) {
        sessions.logout(token(req));
        ResponseCookie cookie = ResponseCookie.from(Sessions.COOKIE, "").httpOnly(true).sameSite("Strict").path("/").maxAge(0).build();
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(Map.of("ok", true));
    }

    @GetMapping("/me")
    public Map<String, Object> me() {
        return me(CurrentUser.get());
    }

    /** The demo's sign-in names, shown on the login page. They all share the configured demo password. */
    @GetMapping("/demo-accounts")
    public List<Map<String, String>> demoAccounts() {
        return directory.people().stream().filter(p -> p.role() != Person.Role.AI)
                .map(p -> Map.of("username", p.username(), "name", p.name(), "title", p.title(), "role", p.role().name()))
                .toList();
    }

    @ExceptionHandler(Sessions.LoginException.class)
    ResponseEntity<Map<String, String>> failed(Sessions.LoginException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
    }

    Map<String, Object> me(Person p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("person", p);
        out.put("company", directory.company());
        out.put("staff", p.role() == Person.Role.AGENT || p.role() == Person.Role.ADMIN);
        out.put("admin", p.role() == Person.Role.ADMIN);
        out.put("avatar", avatars.version(p.id()));
        return out;
    }

    private static String token(HttpServletRequest req) {
        if (req.getCookies() == null) {
            return null;
        }
        for (var c : req.getCookies()) {
            if (Sessions.COOKIE.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }
}
