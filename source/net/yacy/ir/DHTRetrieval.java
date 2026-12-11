/**
 *  DHTRetrieval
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

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.apache.http.entity.mime.content.ContentBody;

import net.yacy.cora.document.encoding.ASCII;
import net.yacy.cora.document.encoding.UTF8;
import net.yacy.cora.document.id.MultiProtocolURL;
import net.yacy.cora.federate.yacy.Distribution;
import net.yacy.cora.protocol.Domains;
import net.yacy.document.Tokenizer;
import net.yacy.ir.SearchQuery.Clause;
import net.yacy.ir.SearchQuery.Field;
import net.yacy.ir.SearchQuery.Occurrence;
import net.yacy.kelondro.data.word.Word;
import net.yacy.kelondro.util.Bitfield;
import net.yacy.peers.DHTSelection;
import net.yacy.peers.Protocol;
import net.yacy.peers.Seed;
import net.yacy.peers.SeedDB;
import net.yacy.repository.Blacklist.BlacklistType;
import net.yacy.search.Switchboard;
import net.yacy.search.SwitchboardConstants;
import net.yacy.utils.crypt;

/**
 * Read-only remote RWI retrieval. Plan once, dispatch independent peer requests with the
 * caller's remaining time budget, and consume replies individually. A caller can also
 * discover postings and fetch metadata for conjunctions spread across several peers.
 * The caller owns scheduling, cancellation and the size of each wave.
 * Submit the jobs from {@code plan(query, Phase.PRIMARY, limit)} independently and consume
 * each {@link Reply#candidates()} as it arrives. If the primary replies lack abstracts for
 * a conjunction, {@code plan(query, Phase.ABSTRACT, limit)} returns discovery jobs. Pass
 * replies for that same query to {@link #followUp} and dispatch its jobs with {@link #fetch}.
 */
public final class DHTRetrieval implements SearchExecution.PeerSource {
    private final Switchboard sb;

    public DHTRetrieval(final Switchboard sb) {
        this.sb = Objects.requireNonNull(sb);
    }

    public enum Phase { PRIMARY, ABSTRACT, SECONDARY }

    /** One conjunction on the wire. Optional-only queries have one alternative per clause. */
    public record Branch(SearchQuery query, List<String> words, String exclude, List<Clause> metadataChecks) { }

    /** An immutable, peer-specific job. Only jobs issued for the current network may be dispatched. */
    public static final class Request {
        final Distribution scheme; // SeedDB.relocate replaces this even when it reuses the database object.
        public final Branch branch;
        final List<String> words;
        final Set<String> urls;
        final String peer;
        final Phase phase;
        final int partitions;

        public Request(final Distribution scheme, final Branch branch, final String peer, final Phase phase,
                final List<String> words, final Collection<String> urls, final int partitions) {
            this.scheme = scheme;
            this.branch = branch;
            this.peer = peer;
            this.phase = phase;
            this.words = List.copyOf(words);
            this.urls = Set.copyOf(urls);
            this.partitions = partitions;
        }

        public String peerHash() { return this.peer; }
        public Phase phase() { return this.phase; }
        public List<String> terms() { return this.words; }
        public Set<String> urlHashes() { return this.urls; }
        Request forWave(final int size) {
            return this.partitions == size ? this : new Request(this.scheme, this.branch, this.peer, this.phase, this.words, this.urls, size);
        }
    }

    /** The match estimate belongs only to this peer and request. Postings are keyed by normalized query word.
     * A peer can use the same empty reply for no hits, throttling or denied access. */
    public record Reply(Request request, List<SearchCandidate> candidates, int peerMatches, int skippedRows,
            boolean truncated, boolean timedOut, Map<String, Set<String>> postings) {
        public Reply {
            candidates = List.copyOf(candidates);
            final Map<String, Set<String>> copy = new HashMap<>();
            postings.forEach((word, urls) -> copy.put(word, Set.copyOf(urls)));
            postings = Map.copyOf(copy);
        }
    }

    public static List<Branch> branches(final SearchQuery query) {
        if (query.filters().collection() != null) throw new UnsupportedOperationException("Remote postings do not identify the local crawl collection");
        if (query.positiveTerms().isEmpty()) return List.of();
        final boolean hasRequired = query.clauses().stream().anyMatch(c -> c.occurrence() == Occurrence.REQUIRED);
        final Set<String> excluded = new LinkedHashSet<>();
        final List<Clause> checks = new ArrayList<>();
        final List<Clause> positive = new ArrayList<>();
        for (final Clause clause : query.clauses()) {
            if (hasRequired && clause.occurrence() == Occurrence.OPTIONAL) continue;
            if (clause.field() == Field.BODY) {
                if (clause.occurrence() == Occurrence.OPTIONAL) continue;
                throw new UnsupportedOperationException("Peer replies do not identify the document body separately");
            }
            if (clause.occurrence() == Occurrence.EXCLUDED) {
                if (clause.field() == Field.ANY && clause.words().size() > 1) {
                    throw new UnsupportedOperationException("Peer replies cannot establish the absence of a phrase in the full document");
                }
                if (clause.field() == Field.ANY) excluded.addAll(clause.words());
                checks.add(clause);
            } else {
                positive.add(clause);
            }
        }
        if (positive.isEmpty()) throw new UnsupportedOperationException("No positive clause can be verified from peer replies");
        final String exclude = hashes(excluded);
        final List<Branch> branches = new ArrayList<>();
        if (hasRequired) {
            final Set<String> words = new LinkedHashSet<>();
            for (final Clause clause : positive) {
                words.addAll(clause.words());
                if (clause.field() != Field.ANY || clause.words().size() > 1) checks.add(clause);
            }
            if (Collections.disjoint(words, excluded)) branches.add(new Branch(query, List.copyOf(words), exclude, List.copyOf(checks)));
        } else {
            for (final Clause clause : new LinkedHashSet<>(positive)) {
                if (!Collections.disjoint(clause.words(), excluded)) continue;
                final List<Clause> alternative = new ArrayList<>(checks);
                if (clause.field() != Field.ANY || clause.words().size() > 1) alternative.add(clause);
                branches.add(new Branch(query, List.copyOf(new LinkedHashSet<>(clause.words())), exclude, List.copyOf(alternative)));
            }
        }
        return branches;
    }

    private static String hashes(final Collection<String> words) {
        final StringBuilder result = new StringBuilder();
        for (final String word : words) result.append(ASCII.String(Word.word2hash(word)));
        return result.toString();
    }

    /**
     * Plan bounded primary searches, or single-word abstract lookups for distributed intersections.
     * Requests from different terms/alternatives take turns within the shared request limit.
     * Queries with no positive word cannot be routed. Hard predicates that require the remote
     * body are rejected before contacting peers.
     */
    public List<Request> plan(final SearchQuery query, final Phase phase, final int maxRequests) {
        return plan(query, phase, maxRequests, List.of());
    }

    @Override
    public List<Request> primaryCandidates(final SearchQuery query, final int waveSize) {
        if (this.sb.getConfigBool(SwitchboardConstants.DEBUG_SEARCH_REMOTE_DHT_OFF, false)) return List.of();
        // Select owners once. The execution only contacts the next wave when the reader needs it.
        return plan(this.sb.peers, cluster(), query, Phase.PRIMARY, Math.max(waveSize, SearchExecution.MAX_COLLECTED), List.of(), true);
    }

    /** During abstract discovery, spend the quota only on words still missing from the primary replies. */
    @Override
    public List<Request> plan(final SearchQuery query, final Phase phase, final int maxRequests, final List<Reply> primaryReplies) {
        if (this.sb.getConfigBool(SwitchboardConstants.DEBUG_SEARCH_REMOTE_DHT_OFF, false)) return List.of();
        return plan(this.sb.peers, cluster(), query, phase, maxRequests, primaryReplies);
    }

    private SortedSet<byte[]> cluster() {
        return this.sb.isRobinsonMode()
                ? (this.sb.clusterhashes == null ? Collections.emptySortedSet() : this.sb.clusterhashes) : null;
    }

    /** A null cluster selects DHT owners. An explicit cluster limits routing to its connected members. */
    public static List<Request> plan(final SeedDB network, final SortedSet<byte[]> cluster, final SearchQuery query,
            final Phase phase, final int maxRequests) {
        return plan(network, cluster, query, phase, maxRequests, List.of());
    }

    public static List<Request> plan(final SeedDB network, final SortedSet<byte[]> cluster, final SearchQuery query,
            final Phase phase, final int maxRequests, final List<Reply> primaryReplies) {
        return plan(network, cluster, query, phase, maxRequests, primaryReplies, false);
    }

    private static List<Request> plan(final SeedDB network, final SortedSet<byte[]> cluster, final SearchQuery query,
            final Phase phase, final int maxRequests, final List<Reply> primaryReplies, final boolean includeReplicas) {
        if (phase != Phase.PRIMARY && phase != Phase.ABSTRACT) throw new IllegalArgumentException("Use followUp for secondary requests");
        if (maxRequests < 0) throw new IllegalArgumentException("Negative request limit");
        final List<Branch> alternatives = branches(query);
        if (maxRequests == 0 || alternatives.isEmpty() || network == null || !network.mySeedIsDefined()
                || network.sizeConnected() == 0) return List.of();
        final List<List<Request>> routes = new ArrayList<>();
        final Distribution scheme = network.scheme;
        final Map<Branch, Set<String>> known = primaryReplies.isEmpty() ? Map.of() : new HashMap<>();
        for (final Reply reply : primaryReplies) {
            final Request r = reply.request();
            if (phase != Phase.ABSTRACT || r.phase != Phase.PRIMARY || r.branch.query() != query || r.scheme != scheme) {
                throw new IllegalArgumentException("Expected primary replies for this query and network");
            }
            known.computeIfAbsent(r.branch, b -> new HashSet<>()).addAll(reply.postings().keySet());
        }
        final Seed self = network.mySeed();
        final Set<String> localAddresses = self.getIPs();
        routing: for (final Branch branch : alternatives) {
            if (phase == Phase.ABSTRACT && branch.words().size() == 1) continue;
            final List<List<String>> termGroups = phase == Phase.PRIMARY ? List.of(branch.words())
                    : branch.words().stream().map(List::of).toList();
            for (final List<String> terms : termGroups) {
                if (phase == Phase.ABSTRACT && known.getOrDefault(branch, Set.of()).contains(terms.get(0))) continue;
                final Collection<Seed> seeds;
                if (cluster != null) {
                    seeds = DHTSelection.selectClusterPeers(network, cluster);
                } else {
                    seeds = DHTSelection.selectDHTSearchTargets(network, Word.words2hashesHandles(terms), 3, 1,
                            includeReplicas ? network.redundancy() : 1, network.redundancy(), ThreadLocalRandom.current());
                }
                final List<Request> route = new ArrayList<>();
                for (final Seed seed : seeds) {
                    if (self.hash.equals(seed.hash) || seed.getIPs().isEmpty() || seed.clash(localAddresses)
                            || (cluster != null && network.getConnected(seed.hash) == null)) continue;
                    route.add(new Request(scheme, branch, seed.hash, phase, terms, Set.of(), 1));
                }
                Collections.shuffle(route, ThreadLocalRandom.current());
                if (!route.isEmpty()) {
                    routes.add(route);
                    if (routes.size() == maxRequests) break routing;
                }
            }
        }
        final List<Request> planned = new ArrayList<>();
        for (int round = 0; planned.size() < maxRequests; round++) {
            final int before = planned.size();
            for (final List<Request> route : routes) {
                if (round < route.size()) planned.add(route.get(round));
                if (planned.size() == maxRequests) break;
            }
            if (planned.size() == before) break;
        }
        return planned.stream().map(r -> r.forWave(planned.size())).toList();
    }

    /**
     * Intersect the union of each word's abstracts by URL hash. Ask a reporting peer for
     * metadata using a word it actually holds. Peers may ignore the wire URL selection,
     * so it is enforced again when decoding. Already delivered primary hits are skipped.
     */
    public static List<Request> followUp(final List<Reply> replies, final int maxRequests, final int urlsPerRequest) {
        if (maxRequests < 0 || urlsPerRequest <= 0) throw new IllegalArgumentException("Invalid follow-up limits");
        if (replies.isEmpty() || maxRequests == 0) return List.of();
        final Request first = replies.get(0).request();
        final Map<Branch, List<Reply>> groups = new LinkedHashMap<>();
        for (final Reply reply : replies) {
            final Request r = reply.request();
            if (r.scheme != first.scheme || r.branch.query() != first.branch.query() || r.phase == Phase.SECONDARY) {
                throw new IllegalArgumentException("Expected primary or abstract replies for one query and network");
            }
            if (r.branch.words().size() > 1) groups.computeIfAbsent(r.branch, k -> new ArrayList<>()).add(reply);
        }
        final List<Request> jobs = new ArrayList<>();
        for (final var group : groups.entrySet()) {
            final Branch branch = group.getKey();
            final Set<String> delivered = new LinkedHashSet<>();
            final Map<String, Set<String>> byWord = new HashMap<>();
            for (final Reply reply : group.getValue()) {
                for (final SearchCandidate c : reply.candidates()) delivered.add(c.document().urlHash());
                reply.postings().forEach((word, urls) -> byWord.computeIfAbsent(word, k -> new LinkedHashSet<>()).addAll(urls));
            }
            if (!byWord.keySet().containsAll(branch.words())) continue;
            final Set<String> common = new TreeSet<>(byWord.get(branch.words().get(0)));
            for (final String word : branch.words()) common.retainAll(byWord.get(word));
            common.removeAll(delivered);
            for (final Reply reply : group.getValue()) {
                for (final var entry : reply.postings().entrySet()) {
                    final List<String> urls = new ArrayList<>();
                    final var iterator = common.iterator();
                    while (iterator.hasNext()) {
                        final String url = iterator.next();
                        if (!entry.getValue().contains(url)) continue;
                        urls.add(url);
                        iterator.remove();
                        if (urls.size() == urlsPerRequest) {
                            jobs.add(new Request(first.scheme, branch, reply.request().peer, Phase.SECONDARY,
                                    List.of(entry.getKey()), urls, 1));
                            if (jobs.size() == maxRequests) return List.copyOf(jobs);
                            urls.clear();
                        }
                    }
                    if (!urls.isEmpty()) jobs.add(new Request(first.scheme, branch, reply.request().peer, Phase.SECONDARY,
                            List.of(entry.getKey()), urls, 1));
                    if (jobs.size() == maxRequests) return List.copyOf(jobs);
                }
            }
        }
        return List.copyOf(jobs);
    }

    /** Run one job. Transport failures throw IOException and a successful empty reply has zero rows. */
    @Override
    public Reply fetch(final Request request, final int limit, final int timeAllowedMillis) throws IOException {
        if (limit < 0 || timeAllowedMillis <= 0) throw new IllegalArgumentException("Invalid row limit or time budget");
        if (this.sb.getConfigBool(SwitchboardConstants.DEBUG_SEARCH_REMOTE_DHT_OFF, false)) throw new IOException("Remote DHT search is disabled");
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeAllowedMillis);
        final SeedDB network = this.sb.peers;
        if (network == null || network.scheme != request.scheme || (this.sb.isRobinsonMode() && (this.sb.clusterhashes == null
                || !this.sb.clusterhashes.contains(ASCII.getBytes(request.peer))))) throw new IOException("Peer outside current network scope");
        final Seed peer = network.getConnected(request.peer);
        final Seed self = network.mySeed();
        if (self == null || peer == null || self.hash.equals(peer.hash)) throw new IOException("Remote peer unavailable");
        if (Switchboard.urlBlacklist == null || this.sb.crawlStacker == null) throw new IOException("URL admission unavailable");
        final boolean https = this.sb.getConfigBool(SwitchboardConstants.REMOTESEARCH_HTTPS_PREFERRED,
                SwitchboardConstants.REMOTESEARCH_HTTPS_PREFERRED_DEFAULT);
        final Set<String> addresses = peer.getIPs();
        if (peer.clash(self.getIPs())) throw new IOException("Target shares the local peer address");
        IOException failure = new IOException("No remote address for peer " + peer.hash);
        for (final String address : addresses) {
            if (Domains.isThisHostIP(Domains.dnsResolve(address))) continue;
            final int remaining = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0 || Thread.currentThread().isInterrupted()) throw new SocketTimeoutException("Peer search budget exhausted");
            final String salt = crypt.randomSalt();
            final Map<String, ContentBody> parts = Protocol.basicRequestParts(this.sb, peer.hash, salt);
            parts.put("myseed", UTF8.StringBody(self.genSeedStr(salt)));
            parts.put("time", UTF8.StringBody(Integer.toString(remaining)));
            parts.put("partitions", UTF8.StringBody(Integer.toString(request.partitions)));
            addSearchParts(parts, request, limit);
            final Map<String, String> table;
            try {
                final MultiProtocolURL base = peer.getPublicMultiprotocolURL(address, https);
                final Protocol.Post post = new Protocol.Post(base, peer.hash, "/yacy/search.html", parts, remaining);
                table = DHTPeerResponse.parseTable(post.getResult(), deadline);
            } catch (final IOException e) {
                failure = e;
                continue;
            }
            return DHTPeerResponse.decode(request, table, limit, deadline, url ->
                    !Switchboard.urlBlacklist.isListed(BlacklistType.SEARCH, url) && this.sb.crawlStacker.urlInAcceptedDomain(url) == null);
        }
        throw failure;
    }

    public static void addSearchParts(final Map<String, ContentBody> parts, final Request r, final int limit) {
        final String include = hashes(r.words);
        parts.put("query", UTF8.StringBody(r.phase == Phase.ABSTRACT ? "" : include));
        parts.put("exclude", UTF8.StringBody(r.branch.exclude()));
        parts.put("count", UTF8.StringBody(Integer.toString(limit)));
        if (r.phase == Phase.ABSTRACT || (r.phase == Phase.PRIMARY && r.words.size() > 1)) parts.put("abstracts", UTF8.StringBody(include));
        if (!r.urls.isEmpty()) parts.put("urls", UTF8.StringBody(String.join("", r.urls)));
        final SearchQuery.Filters filters = r.branch.query().filters();
        if (filters.indexOnly()) {
            final Bitfield flags = new Bitfield(4);
            flags.set(Tokenizer.flag_cat_indexof, true);
            parts.put("constraint", UTF8.StringBody(flags.exportB64()));
        }
        if (filters.domain() != SearchQuery.Domain.ALL) {
            parts.put("contentdom", UTF8.StringBody(filters.domain().name().toLowerCase(Locale.ROOT)));
            parts.put("strictContentDom", UTF8.StringBody(Boolean.toString(filters.strict())));
        }
        if (filters.site() != null) parts.put("sitehost", UTF8.StringBody(filters.site()));
        if (filters.filetype() != null) parts.put("filetype", UTF8.StringBody(filters.filetype()));
        if (filters.language() != null) {
            parts.put("language", UTF8.StringBody(filters.language()));
            // language sets the ranking preference. The receiver parses the hard filter from modifier.
            if (filters.language().length() == 2) parts.put("modifier", UTF8.StringBody("/language/" + filters.language()));
        }
    }
}
