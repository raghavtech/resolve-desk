package com.resolvedesk.web;

import com.resolvedesk.config.SettingsService;
import com.resolvedesk.org.Directory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class RoleGrantsTest {
    @TempDir Path temp;

    @Test
    void eachRoleShowsWhereItComesFrom() throws Exception {
        Directory d = new Directory(new SettingsService(temp.toString()));

        // An admin: Agent through both groups and through Admin, Admin assigned directly.
        var priya = OrgController.grants(d.get("E1100"), d.directRole("E1100"), d.groups());
        assertThat(priya).extracting(OrgController.RoleGrant::id).containsExactly("employee", "agent", "admin");
        assertThat(priya.get(1).sources()).containsExactly("Group: Service Desk", "Group: Identity & Access", "Included in Admin");
        assertThat(priya.get(2).sources()).containsExactly("Assigned directly");

        // An agent gets Agent from their group.
        assertThat(OrgController.grants(d.get("E1101"), d.directRole("E1101"), d.groups()).get(1).sources()).containsExactly("Group: Service Desk");
        // An employee only has the base role; the AI has its own.
        assertThat(OrgController.grants(d.get("E2011"), d.directRole("E2011"), d.groups())).extracting(OrgController.RoleGrant::id).containsExactly("employee");
        assertThat(OrgController.grants(d.get(Directory.AI_ID), d.directRole(Directory.AI_ID), d.groups())).extracting(OrgController.RoleGrant::id).containsExactly("ai");

        // Groups have managers and grant Agent.
        assertThat(d.groups()).allSatisfy(g -> {
            assertThat(g.manager()).isNotNull();
            assertThat(g.roles()).containsExactly("agent");
        });
    }
}
