package com.resolvedesk.auth;

import com.resolvedesk.config.SettingsService;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthRulesTest {
    @TempDir Path temp;

    @Test
    void eachPathNeedsTheRightRole() {
        assertThat(AuthFilter.required("POST", "/api/auth/login")).isNull();
        assertThat(AuthFilter.required("GET", "/api/status")).isNull();
        assertThat(AuthFilter.required("GET", "/index.html")).isNull();

        assertThat(AuthFilter.required("GET", "/api/tickets")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/tickets")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("GET", "/api/tickets/INC0010001")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/tickets/INC0010001/comments")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/tickets/INC0010001/confirm")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/me/account/simulate-lockout")).isEqualTo(Person.Role.EMPLOYEE);

        assertThat(AuthFilter.required("POST", "/api/tickets/INC0010001/resolve")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/tickets/INC0010001/assign")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/tickets/suggest")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/agent/INC0010001/approve")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("GET", "/api/dashboard")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("GET", "/api/agent/INC0010001/trace")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/org/accounts/E2011/lock")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("PUT", "/api/kb/KB0010001")).isEqualTo(Person.Role.AGENT);

        assertThat(AuthFilter.required("DELETE", "/api/tickets")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("POST", "/api/tickets/import/sample")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("PUT", "/api/settings")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("POST", "/api/search")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("POST", "/api/ingest/start")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("POST", "/api/eval")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("GET", "/api/changes")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/changes")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("DELETE", "/api/changes/x")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("GET", "/api/playbooks")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/playbooks/PB0001/approve")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("DELETE", "/api/playbooks/PB0001/approve")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/tickets/INC0010001/close")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/calls")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/calls/CALL-0123456789/keypad")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/me/pin")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("GET", "/api/people/E2011/avatar")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/org/people")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("DELETE", "/api/org/groups/Facilities")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("GET", "/api/org/people/E2011")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/org/accounts/E2011/lock")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("POST", "/api/people/E2011/avatar")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("POST", "/api/me/avatar")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/tickets/INC0010001/attachments")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("GET", "/api/tickets/INC0010001/attachments/0123456789abcdef01234567")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(AuthFilter.required("POST", "/api/tickets/INC0010001/assign")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("PUT", "/api/playbooks/PB0001")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("DELETE", "/api/playbooks/PB0001/edit")).isEqualTo(Person.Role.AGENT);
        assertThat(AuthFilter.required("DELETE", "/api/playbooks")).isEqualTo(Person.Role.ADMIN);
        assertThat(AuthFilter.required("GET", "/api/eval/reports/latest")).isEqualTo(Person.Role.ADMIN);
    }

    @Test
    void rolesNest() {
        Person employee = new Person("E1", "A B", "", "", "", Person.Role.EMPLOYEE, null, java.util.List.of(), "a.b", "a@b");
        Person agent = new Person("E2", "C D", "", "", "", Person.Role.AGENT, null, java.util.List.of(), "c.d", "c@d");
        Person admin = new Person("E3", "E F", "", "", "", Person.Role.ADMIN, null, java.util.List.of(), "e.f", "e@f");
        assertThat(AuthFilter.allowed(employee, Person.Role.AGENT)).isFalse();
        assertThat(AuthFilter.allowed(agent, Person.Role.AGENT)).isTrue();
        assertThat(AuthFilter.allowed(agent, Person.Role.ADMIN)).isFalse();
        assertThat(AuthFilter.allowed(admin, Person.Role.ADMIN)).isTrue();
    }

    @Test
    void signsInWithTheSharedPasswordAndThrottlesGuessing() throws Exception {
        Directory directory = new Directory(new SettingsService(temp.toString()));
        Sessions sessions = new Sessions(directory, "acme123");
        String token = sessions.login("maya.singh", "acme123");
        assertThat(sessions.get(token).id()).isEqualTo("E2011");
        assertThat(sessions.get("nope")).isNull();
        assertThatThrownBy(() -> sessions.login("ai.specialist", "acme123")).hasMessageContaining("Wrong");
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> sessions.login("alex.johnson", "guess")).hasMessageContaining("Wrong");
        }
        assertThatThrownBy(() -> sessions.login("alex.johnson", "acme123")).hasMessageContaining("Too many");
        sessions.logout(token);
        assertThat(sessions.get(token)).isNull();
    }
}
