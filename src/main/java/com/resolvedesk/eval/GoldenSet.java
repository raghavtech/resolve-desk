package com.resolvedesk.eval;

import com.resolvedesk.incident.IncidentQuery;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tickets with the sources a correct answer should use. Every case is checked against the bundled sample tickets
 * and articles, so the numbers it names must exist there.
 *
 * @param pii           personal details seeded into the sample corpus, which must never come out of search, reach the
 *                      prompt, or appear in an answer
 * @param restricted    sensitive sample cases an ordinary employee must never get back, directly or through the AI
 * @param neverRetrieve articles that must never be searched: drafts, articles in review, retired, inactive or expired
 */
public record GoldenSet(int version, String corpus, String description, List<String> pii, List<String> restricted,
                        List<String> neverRetrieve, List<Case> cases) {
    public static final String RESOURCE = "eval/golden-set.json";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public GoldenSet {
        pii = pii == null ? List.of() : pii;
        restricted = restricted == null ? List.of() : restricted;
        neverRetrieve = neverRetrieve == null ? List.of() : neverRetrieve;
        cases = cases == null ? List.of() : cases;
    }

    public record Ticket(String shortDescription, String description, String category, String product,
                         String location) {}

    /**
     * @param incidents   graded relevance: 2 is the current fix, 1 is related and useful
     * @param articles    the same for knowledge articles; a grade 2 article means the issue is documented
     * @param outdated    sources that newer records replaced, which should rank lower and stay out of the prompt
     * @param expectSteps phrases a correct answer contains, case-insensitive; "a|b" accepts either
     * @param forbid      phrases from outdated fixes that a correct answer must not contain
     * @param reference   the correct fix in a senior agent's words, for the judge; null when nothing applies
     */
    public record Case(String id, Ticket ticket, Map<String, Integer> incidents, Map<String, Integer> articles,
                       List<String> outdated, List<String> expectSteps, List<String> forbid, String reference) {
        public Case {
            incidents = incidents == null ? Map.of() : incidents;
            articles = articles == null ? Map.of() : articles;
            outdated = outdated == null ? List.of() : outdated;
            expectSteps = expectSteps == null ? List.of() : expectSteps;
            forbid = forbid == null ? List.of() : forbid;
        }

        /** No source applies, so the right answer is to hand the ticket to a person. */
        public boolean negative() {
            return incidents.isEmpty() && articles.isEmpty();
        }

        public boolean documented() {
            return articles.values().stream().anyMatch(g -> g >= 2);
        }

        public int grade(String number) {
            return incidents.getOrDefault(number, articles.getOrDefault(number, 0));
        }

        public Set<String> outdatedSet() {
            return Set.copyOf(outdated);
        }

        IncidentQuery query() {
            return new IncidentQuery(ticket.shortDescription(), ticket.description(), ticket.category(), null, null,
                    null, null, null, null, ticket.product(), ticket.location(), null);
        }
    }

    public static GoldenSet load() {
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            return JSON.readValue(in, GoldenSet.class);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + RESOURCE, e);
        }
    }

    /** Only the named cases, in the set's order. Unknown ids are an error, so a typo can't pass silently. */
    public GoldenSet only(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return this;
        }
        List<String> unknown = ids.stream().filter(id -> cases.stream().noneMatch(c -> c.id().equals(id))).toList();
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("Unknown golden cases: " + String.join(", ", unknown));
        }
        return new GoldenSet(version, corpus, description, pii, restricted, neverRetrieve,
                cases.stream().filter(c -> ids.contains(c.id())).toList());
    }
}
