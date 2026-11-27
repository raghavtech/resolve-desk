package com.resolvedesk.incident;

import com.resolvedesk.org.Person;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermQuery;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * Who a search or a ticket list runs for. Restricted tickets are seen only by their requester, their assignee and
 * the members of the groups they're shared with; everything else is public. Searches always run as someone:
 * the employee who asked, the requester whose ticket the AI specialist is working, or {@link #PUBLIC} for what
 * everyone will read, such as a knowledge article draft.
 *
 * <p>The IT admin has no automatic access to restricted cases: running the system is not a reason to read
 * someone's medical or disciplinary case.
 *
 * @param groupKeys    the person's support groups, lowercase
 * @param unrestricted sees everything; only for internal work that shows no ticket to anyone, like counts
 */
public record Viewer(String personId, String label, Set<String> groupKeys, boolean unrestricted) {
    /** Sees public tickets only. */
    public static final Viewer PUBLIC = new Viewer(null, "public", Set.of(), false);
    /** Sees everything. Never for results a person reads. */
    public static final Viewer SYSTEM = new Viewer(null, "system", Set.of(), true);

    public Viewer {
        groupKeys = groupKeys == null ? Set.of() : Set.copyOf(groupKeys);
    }

    public static Viewer of(Person p) {
        if (p == null) {
            return PUBLIC;
        }
        Set<String> groups = p.groups() == null ? Set.of()
                : p.groups().stream().map(LuceneStore::key).collect(Collectors.toSet());
        return new Viewer(p.id(), p.staff() ? "staff" : "employee", groups, false);
    }

    public boolean canSee(Ticket t) {
        if (t == null) {
            return false;
        }
        if (unrestricted || !t.access().restricted()) {
            return true;
        }
        if (personId != null && (personId.equals(t.requesterId()) || personId.equals(t.assignedTo()))) {
            return true;
        }
        return t.access().groups().stream().map(LuceneStore::key).anyMatch(groupKeys::contains);
    }

    /** The same rule as {@link #canSee}, as a Lucene filter, so restricted tickets are never retrieved at all. */
    Query filter() {
        BooleanQuery.Builder b = new BooleanQuery.Builder()
                .add(new BooleanQuery.Builder()
                        .add(new MatchAllDocsQuery(), BooleanClause.Occur.FILTER)
                        .add(new TermQuery(new Term(IncidentIndex.ACCESS, "restricted")), BooleanClause.Occur.MUST_NOT)
                        .build(), BooleanClause.Occur.SHOULD);
        for (String g : groupKeys) {
            b.add(new TermQuery(new Term(IncidentIndex.ALLOWED_GROUP, g)), BooleanClause.Occur.SHOULD);
        }
        if (personId != null) {
            b.add(new TermQuery(new Term(IncidentIndex.REQUESTER_ID, personId)), BooleanClause.Occur.SHOULD);
            b.add(new TermQuery(new Term(IncidentIndex.ASSIGNED_TO, personId)), BooleanClause.Occur.SHOULD);
        }
        return b.setMinimumNumberShouldMatch(1).build();
    }
}
