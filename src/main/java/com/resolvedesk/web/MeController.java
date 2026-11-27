package com.resolvedesk.web;

import com.resolvedesk.auth.CurrentUser;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The signed-in person's own network account, simulated inbox and password reset. */
@RestController
@RequestMapping("/api/me")
public class MeController {
    private final Directory directory;

    public MeController(Directory directory) {
        this.directory = directory;
    }

    @GetMapping("/account")
    public Directory.Account account() {
        return directory.account(CurrentUser.get().id());
    }

    /** For the demo: as if someone typed the wrong network password five times. */
    @PostMapping("/account/simulate-lockout")
    public Directory.Account simulateLockout() {
        return directory.failSignIns(CurrentUser.get().id(), Directory.LOCKOUT_THRESHOLD);
    }

    /** Staff see every message with {@code all=true}, which helps when demonstrating a flow for someone else. */
    @GetMapping("/inbox")
    public List<Directory.Message> inbox(@RequestParam(defaultValue = "false") boolean all) {
        Person p = CurrentUser.get();
        return directory.inbox(all && p.staff() ? null : p.id(), 100);
    }

    /** Unread messages, for the sidebar badge. */
    @GetMapping("/inbox/unread")
    public Map<String, Long> unread() {
        return Map.of("count", directory.unread(CurrentUser.get().id()));
    }

    @PostMapping("/inbox/{id}/read")
    public Directory.Message read(@PathVariable String id) {
        return directory.markRead(CurrentUser.get().id(), id);
    }

    @GetMapping("/reset/{token}")
    public Map<String, Object> resetLink(@PathVariable String token) {
        Directory.ResetLink r = directory.resetLink(token);
        Person p = CurrentUser.get();
        Map<String, Object> out = new LinkedHashMap<>();
        boolean mine = r != null && r.personId.equals(p.id());
        out.put("valid", mine && directory.resetLinkActive(token));
        out.put("used", mine && r.usedAt != null);
        out.put("expiresAt", mine ? r.expiresAt : null);
        out.put("mine", mine);
        return out;
    }

    public record NewPassword(String password) {}

    @PostMapping("/reset/{token}")
    public Directory.Account reset(@PathVariable String token, @RequestBody NewPassword req) {
        return directory.completeReset(token, CurrentUser.get().id(), req.password());
    }
}
