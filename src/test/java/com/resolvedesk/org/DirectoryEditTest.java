package com.resolvedesk.org;

import com.resolvedesk.config.SettingsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DirectoryEditTest {
    @TempDir Path temp;

    private Directory directory() throws Exception {
        return new Directory(new SettingsService(temp.toString()));
    }

    private static Directory.PersonInput person(String name, Person.Role role, String manager) {
        return new Directory.PersonInput(name, "Analyst", "IT", "London", role, manager, List.of());
    }

    @Test
    void newPeopleGetAnIdAUniqueUsernameAndAreSaved() throws Exception {
        Directory d = directory();
        Person p = d.createPerson(person("Maya Singh", Person.Role.EMPLOYEE, "E1100"));
        assertThat(p.id()).isEqualTo("E2032");
        assertThat(p.username()).isEqualTo("maya.singh2");
        assertThat(p.email()).isEqualTo("maya.singh2@acme.example");
        // Saved: a fresh directory on the same data folder has them.
        assertThat(directory().get("E2032").name()).isEqualTo("Maya Singh");
        assertThatThrownBy(() -> d.createPerson(person(" ", Person.Role.EMPLOYEE, null))).hasMessageContaining("Name is required");
    }

    @Test
    void joiningASupportGroupGrantsAgentAndLeavingTakesItAway() throws Exception {
        Directory d = directory();
        assertThat(d.get("E2011").role()).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(d.addMember("Service Desk", "E2011").role()).isEqualTo(Person.Role.AGENT);
        assertThat(d.members("Service Desk")).extracting(Person::id).contains("E2011");
        assertThat(d.removeMember("Service Desk", "E2011").role()).isEqualTo(Person.Role.EMPLOYEE);
        // A seeded agent has Agent from their group, so leaving it makes them an employee.
        assertThat(d.directRole("E1101")).isEqualTo(Person.Role.EMPLOYEE);
        assertThat(d.removeMember("Service Desk", "E1101").role()).isEqualTo(Person.Role.EMPLOYEE);
    }

    @Test
    void theLastAdminCantBeRemovedAndNobodyDeactivatesThemselves() throws Exception {
        Directory d = directory();
        assertThatThrownBy(() -> d.setActive("E1100", false, "E1100")).hasMessageContaining("yourself");
        assertThatThrownBy(() -> d.setActive("E1100", false, "E1101")).hasMessageContaining("no active admin");
        assertThatThrownBy(() -> d.updatePerson("E1100", person("Priya Raman", Person.Role.EMPLOYEE, "E1000"), "E1101"))
                .hasMessageContaining("no active admin");
        assertThat(d.get("E1100").role()).isEqualTo(Person.Role.ADMIN);

        d.setActive("E2011", false, "E1100");
        assertThat(d.byUsername("maya.singh")).isNull();
        assertThat(d.active("E2011")).isFalse();
        d.setActive("E2011", true, "E1100");
        assertThat(d.byUsername("maya.singh")).isNotNull();
    }

    @Test
    void deletingSomeoneMovesTheirReportsUpAndGroupManagersMustBeReplacedFirst() throws Exception {
        Directory d = directory();
        assertThatThrownBy(() -> d.deletePerson("E1200", "E1100")).hasMessageContaining("manages");
        d.deletePerson("E2010", "E1100");
        assertThat(d.get("E2010")).isNull();
        assertThat(d.get("E2011").manager()).isEqualTo("E1000");
        assertThatThrownBy(() -> d.deletePerson("E1100", "E1100")).hasMessageContaining("yourself");
        assertThatThrownBy(() -> d.deletePerson(Directory.AI_ID, "E1100")).hasMessageContaining("AI specialist");
        // No reporting loops: Jordan can't report to someone who reports to Jordan.
        assertThatThrownBy(() -> d.updatePerson("E1000", new Directory.PersonInput("Jordan Lee", "CEO", "EXEC", "New York",
                Person.Role.EMPLOYEE, "E2011", null), "E1100")).hasMessageContaining("loop");
    }

    @Test
    void groupsCanBeCreatedUpdatedAndDeleted() throws Exception {
        Directory d = directory();
        d.createGroup(new Directory.GroupInput("Facilities", "IT", "Desks, badges and rooms.", "E1100", List.of("agent"), null));
        assertThat(d.ai().groups()).contains("Facilities");
        assertThatThrownBy(() -> d.createGroup(new Directory.GroupInput("facilities", "IT", "x", null, List.of(), null)))
                .hasMessageContaining("already");
        assertThatThrownBy(() -> d.createGroup(new Directory.GroupInput("Exec", "IT", "x", null, List.of("admin"), null)))
                .hasMessageContaining("only these roles");

        d.addMember("Facilities", "E2012");
        assertThat(d.get("E2012").role()).isEqualTo(Person.Role.AGENT);
        var updated = d.updateGroup("Facilities", new Directory.GroupInput(null, "HR", "Rooms only.", "E1200", List.of(), false));
        assertThat(updated.manager()).isEqualTo("E1200");
        assertThat(d.ai().groups()).doesNotContain("Facilities");
        // Without the Agent grant, its members are employees again.
        assertThat(d.get("E2012").role()).isEqualTo(Person.Role.EMPLOYEE);

        d.deleteGroup("Facilities");
        assertThat(d.groups()).extracting(Directory.Group::name).doesNotContain("Facilities");
        assertThat(d.get("E2012").groups()).doesNotContain("Facilities");
    }
}
