/**
 *  SearchSessions
 *  Copyright 2026 by Michael Peter Christen
 *  First released 02.12.2026 at https://yacy.net
 *
 *  This library is free software; you can redistribute it and/or
 *  modify it under the terms of the GNU Lesser General Public
 *  License as published by the Free Software Foundation; either
 *  version 2.1 of the License, or (at your option) any later version.
 *
 *  This library is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 *  Lesser General Public License for more details.
 *
 *  You should have received a copy of the GNU Lesser General Public License
 *  along with this program in the file lgpl21.txt
 *  If not, see <http://www.gnu.org/licenses/>.
 */

package net.yacy.ir;

import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** The search servlet serializes cache lookups, worker admission and changes of index/network under one lock. */
public final class SearchSessions {
    private static final int INTERACTIVE_BUDGET_MS = 4000;
    
    public record Session(String handle, SearchExecution.Run run, SearchQuery query, String client, boolean admin, boolean global, long created) { }

    private final LinkedHashMap<String, Session> sessions = new LinkedHashMap<>(32, 0.75f, true);
    private final SearchExecution execution;

    public SearchSessions(final SearchExecution execution) {
        this.execution = execution;
    }

    public void expire(final long now) {
        this.sessions.values().removeIf(s -> now - s.created() >= TimeUnit.MINUTES.toNanos(10));
    }

    public Session get(final String handle, final String client, final boolean admin, final boolean globalAllowed) {
        final Session s = this.sessions.get(handle);
        return s != null && s.client().equals(client) && s.admin() == admin && (!s.global() || globalAllowed) ? s : null;
    }

    public Session search(final SearchQuery query, final String client, final boolean admin, final boolean global,
            final boolean allowPeerWork, final long now) {
        return search(query, client, admin, global, allowPeerWork, now, INTERACTIVE_BUDGET_MS, this.execution.defaultLimits);
    }

    public Session search(final SearchQuery query, final String client, final boolean admin, final boolean global,
            final boolean allowPeerWork, final long now, final int budgetMillis, final SearchExecution.Limits limits) {
        Session match = null;
        Session local = null;
        for (final Session s : this.sessions.values()) {
            if (!s.client().equals(client) || s.admin() != admin || !s.query().filters().equals(query.filters())
                    || !s.query().clauses().equals(query.clauses())) continue;
            if (s.global() == global) {
                match = s;
                break;
            }
            if (!s.global()) local = s;
        }
        // A peer-work rate limit still permits reading an authorized cached global search.
        if (global && match == null) match = local;
        final boolean peers = global && allowPeerWork;
        final SearchExecution.Scope scope = peers ? SearchExecution.Scope.COMBINED : SearchExecution.Scope.LOCAL;
        final Session result;
        if (match != null) {
            Session updated = match;
            final boolean combined = match.global() || peers;
            try {
                final var run = match.run().enrich(combined ? SearchExecution.Scope.COMBINED : scope, budgetMillis, SearchExecution.MAX_COLLECTED, peers, limits);
                if (run != match.run()) {
                    // A cached global run can refresh local copies even while new peer work is rate-limited.
                    final String handle = match.global() == combined ? match.handle() : UUID.randomUUID().toString();
                    updated = new Session(handle, run, match.query(), client, admin, combined, match.created());
                }
            } catch (final RejectedExecutionException busy) {
                // All workers are occupied. The collected evidence remains readable.
            }
            result = updated;
        } else {
            final var run = this.execution.start(query, scope, budgetMillis, null, limits);
            result = new Session(UUID.randomUUID().toString(), run, query, client, admin, peers, now);
        }
        this.sessions.put(result.handle(), result);
        if (this.sessions.size() > 32) this.sessions.remove(this.sessions.keySet().iterator().next()).run().cancel();
        return result;
    }

    /** Caller holds the session lock and has checked ownership and admission for new work. */
    public Session nextPage(final Session session, final long revision, final boolean allowPeers) {
        final Session latest = this.sessions.get(session.handle());
        if (latest != session) throw new IllegalArgumentException("Expected the current session");
        final var run = session.run().nextPage(revision, session.global() && allowPeers, INTERACTIVE_BUDGET_MS);
        if (run == session.run()) return session;
        final var updated = new Session(session.handle(), run, session.query(), session.client(), session.admin(), session.global(), session.created());
        this.sessions.put(updated.handle(), updated);
        return updated;
    }
}
