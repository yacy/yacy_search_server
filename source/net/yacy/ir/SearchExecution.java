/**
 *  SearchExecution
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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import net.yacy.ir.DHTRetrieval.Phase;
import net.yacy.ir.DHTRetrieval.Reply;
import net.yacy.ir.DHTRetrieval.Request;
import net.yacy.ir.SearchRanker.RankedHit;

/**
 * Executes authorized searches against embedded Solr, the remote DHT and peer Solr. Share one instance
 * across callers. It owns its workers, while the caller owns the connectors and their lifetime.
 * Start a run, read or wait for a ranked snapshot, and cancel the run when the reader leaves.
 * <pre>{@code
 * var run = execution.start(query, Scope.COMBINED, 2500);
 * var first = run.awaitFirst(250);
 * var next = run.awaitUpdate(first.revision(), 500);
 * var last = run.awaitFinal();
 * }</pre>
 */
public final class SearchExecution implements AutoCloseable {
    public static final int MAX_COLLECTED = 1000;
    @FunctionalInterface
    public interface LocalSource {
        SolrRetrieval.Result search(SearchQuery query, int rows, int timeAllowedMillis) throws IOException;
    }

    /** Match previously remote-only IDs with the same clauses, filters and stored evidence as a local search. */
    public interface LocalIndex extends LocalSource {
        SolrRetrieval.Result matchHashes(SearchQuery query, Set<String> hashes, int timeAllowedMillis) throws IOException;
    }

    public interface PagedLocalIndex extends LocalIndex {
        SolrRetrieval.Result search(SearchQuery query, int offset, int rows, int timeAllowedMillis) throws IOException;
    }

    /** Plan for the current network and fetch each routed job using the existing remote search protocol. */
    public interface PeerSource {
        List<Request> plan(SearchQuery query, Phase phase, int maxRequests, List<Reply> primaryReplies);
        /** Additional eligible routes can be retained for later pages. Planning does no peer I/O. */
        default List<Request> primaryCandidates(final SearchQuery query, final int waveSize) {
            return plan(query, Phase.PRIMARY, waveSize, List.of());
        }
        Reply fetch(Request request, int rows, int timeAllowedMillis) throws IOException;
    }

    public enum Scope { LOCAL, DHT, COMBINED }
    public enum State { RUNNING, FINISHED, TIMED_OUT, CANCELLED }
    public enum Stage { SOLR, SOLR_REFRESH, ROUTING, PRIMARY, ABSTRACT_ROUTING, ABSTRACT, FOLLOW_UP_ROUTING, SECONDARY,
        REMOTE_SOLR_ROUTING, REMOTE_SOLR;
        boolean local() { return this == SOLR || this == SOLR_REFRESH; }
    }
    public enum Outcome { COMPLETE, LIMITED, TIMED_OUT, UNSUPPORTED, FAILED, CANCELLED }

    /** Fixed shortlist quotas per run. Set secondaryRequests to zero for primary-only DHT searches. */
    public record Limits(int solrRows, int peerRows, int primaryRequests, int abstractRequests, int secondaryRequests,
            int remoteSolrRequests) {
        public Limits(final int solrRows, final int peerRows, final int primaryRequests, final int abstractRequests,
                final int secondaryRequests) {
            this(solrRows, peerRows, primaryRequests, abstractRequests, secondaryRequests, 0);
        }

        public Limits {
            if (solrRows < 0 || peerRows < 1 || primaryRequests < 1 || abstractRequests < 0 || secondaryRequests < 0
                    || remoteSolrRequests < 0) {
                throw new IllegalArgumentException("Invalid search limits");
            }
        }
    }

    /** One terminal outcome per registered operation. Match counts are per source, or -1 if unavailable. */
    public record Report(Stage stage, String peerHash, List<String> terms, Outcome outcome, int admitted,
            long matches, boolean exactMatches, int skipped, String detail) {
        public Report { terms = List.copyOf(terms); }
    }

    /** An immutable view. Pending peers have queued or executing requests and may already have a report from another
     * request. FINISHED means all scheduled work settled, including source failures. */
    public record Snapshot(long revision, State state, List<RankedHit> hits, List<Report> reports, List<String> pendingPeers,
            int solrOffset, boolean moreSolr, int remainingPrimary) {
        public Snapshot {
            hits = List.copyOf(hits);
            reports = List.copyOf(reports);
            pendingPeers = List.copyOf(pendingPeers);
        }
        public Snapshot(final long revision, final State state, final List<RankedHit> hits, final List<Report> reports, final List<String> pendingPeers) {
            this(revision, state, hits, reports, pendingPeers, 0, false, 0);
        }
        public boolean hasMore() {
            return state != State.RUNNING && state != State.CANCELLED && hits.size() < MAX_COLLECTED && (moreSolr || remainingPrimary > 0);
        }
        public Snapshot(final long revision, final State state, final List<RankedHit> hits, final List<Report> reports) {
            this(revision, state, hits, reports, List.of());
        }
    }

    private record Batch(List<SearchCandidate> candidates, Outcome outcome, long matches, boolean exact, int skipped) { }
    private static final Batch PLANNED = new Batch(List.of(), Outcome.COMPLETE, -1, false, 0);

    @FunctionalInterface
    private interface Work<T> {
        T execute(int millis) throws IOException;
    }

    /** Mutated under the run lock. Keep registration order for reporting and DHT intersections. */
    private static final class Job<T> {
        final Stage stage;
        final String peerHash;
        final List<String> terms;
        FutureTask<Void> future;
        Report report;
        T result;

        Job(final Stage stage, final String peerHash, final List<String> terms) {
            this.stage = stage;
            this.peerHash = peerHash;
            this.terms = terms;
        }
    }

    private final LocalSource solr;
    private final PeerSource dht;
    private final RemoteSolrRetrieval remoteSolr;
    final Limits defaultLimits;
    private final int maxRuns;
    private final Set<Run> active = new HashSet<>();
    private final ThreadPoolExecutor coordinators, solrWorkers, peerWorkers;
    private boolean closed;

    public SearchExecution(final LocalSource solr, final PeerSource dht) {
        this(solr, dht, new Limits(40, 10, 4, 4, 2), 8, 8);
    }

    /**
     * A source may be omitted when callers use only the other scope. Each source has its own
     * worker limit so slow peer I/O cannot occupy the slots used by the embedded index.
     */
    public SearchExecution(final LocalSource solr, final PeerSource dht, final Limits limits,
            final int maxRuns, final int workersPerSource) {
        this(solr, dht, null, limits, maxRuns, workersPerSource);
    }

    public SearchExecution(final LocalSource solr, final PeerSource dht, final RemoteSolrRetrieval remoteSolr, final Limits limits,
            final int maxRuns, final int workersPerSource) {
        this.solr = solr;
        this.dht = dht;
        this.remoteSolr = remoteSolr;
        this.defaultLimits = Objects.requireNonNull(limits);
        if (maxRuns < 1 || workersPerSource < 1) throw new IllegalArgumentException("Expected positive worker and run limits");
        this.maxRuns = maxRuns;
        final long slots = 4L + limits.primaryRequests() + limits.abstractRequests() + limits.secondaryRequests() + limits.remoteSolrRequests();
        final int queueSize = Math.toIntExact(Math.multiplyExact(slots, maxRuns));
        this.coordinators = pool(maxRuns, maxRuns, "YaCy IR coordinator");
        this.solrWorkers = pool(Math.min(maxRuns, workersPerSource), maxRuns, "YaCy IR Solr");
        this.peerWorkers = pool(workersPerSource, queueSize, "YaCy IR peers");
    }

    private static ThreadPoolExecutor pool(final int threads, final int queueSize, final String name) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(queueSize), r -> {
            final Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    public Run start(final SearchQuery query, final Scope scope, final int budgetMillis) {
        return start(query, scope, budgetMillis, null);
    }

    /**
     * The caller supplies the effective scope and a latency budget covering term preparation,
     * planning, queue time and retrieval. Reserve 10% (at most 50 ms) for ranking the final
     * shortlist. Snapshot ranking is synchronous and its actual cost depends on the admitted rows.
     */
    public Run start(final SearchQuery query, final Scope scope, final int budgetMillis,
            final SearchRanker.TermWeightProvider weights) {
        return start(query, scope, budgetMillis, weights, this.defaultLimits);
    }

    Run start(final SearchQuery query, final Scope scope, final int budgetMillis,
            final SearchRanker.TermWeightProvider weights, final Limits limits) {
        Objects.requireNonNull(scope);
        if (budgetMillis < 1) throw new IllegalArgumentException("Expected positive search budget");
        if ((scope != Scope.DHT && this.solr == null) || (scope != Scope.LOCAL && this.dht == null)) {
            throw new IllegalArgumentException("Missing source for " + scope);
        }
        final long start = System.nanoTime();
        final SearchRanker ranker = weights == null ? new SearchRanker(query) : new SearchRanker(query, weights);
        return schedule(new Run(query, scope, ranker, limits, start, budgetMillis, null, null, Set.of(),
                scope != Scope.DHT, scope != Scope.LOCAL, false));
    }

    private synchronized Run schedule(final Run run) {
        if (this.closed || this.active.size() >= this.maxRuns) throw new RejectedExecutionException("Search service closed or full");
        run.coordinator = run::execute;
        this.coordinators.execute(run.coordinator);
        this.active.add(run); // finish() takes this same lock to release the slot.
        return run;
    }

    public final class Run {
        private final SearchQuery query;
        private final Scope scope;
        private final SearchRanker ranker;
        private final Limits limits;
        private final long start, budget, deadline;
        private final List<Job<?>> jobs = new ArrayList<>();
        private final List<SearchCandidate> candidates = new ArrayList<>();
        private State state = State.RUNNING;
        private long revision;
        private Snapshot cached;
        private List<RankedHit> previousHits;
        private final Report previousSolr;
        private final Set<String> refreshHashes;
        private final boolean searchLocal, searchPeers;
        private final boolean nextPage;
        private final int localStart, localRows;
        private int nextLocal;
        private boolean moreLocal;
        private List<Request> unasked;
        private Runnable coordinator;

        private Run(final SearchQuery query, final Scope scope, final SearchRanker ranker, final Limits limits, final long start,
                final int millis, final Run previous, final Report previousSolr, final Set<String> refreshHashes,
                final boolean searchLocal, final boolean searchPeers, final boolean nextPage) {
            this.query = query;
            this.scope = scope;
            this.ranker = ranker;
            this.limits = Objects.requireNonNull(limits);
            this.start = start;
            this.budget = TimeUnit.MILLISECONDS.toNanos(millis - Math.min(50, millis / 10));
            this.deadline = this.start + this.budget;
            final Snapshot snapshot = previous == null ? null : previous.snapshot();
            this.previousHits = snapshot == null ? List.of() : snapshot.hits();
            this.revision = snapshot == null ? 0 : snapshot.revision() + 1;
            this.nextPage = nextPage;
            this.localStart = snapshot == null ? 0 : snapshot.solrOffset();
            this.nextLocal = this.localStart;
            this.localRows = nextPage ? limits.solrRows() : Math.max(0, limits.solrRows() - this.localStart);
            this.moreLocal = snapshot != null && snapshot.moreSolr();
            this.unasked = previous == null ? List.of() : previous.unasked;
            this.previousSolr = previousSolr;
            this.refreshHashes = refreshHashes;
            this.searchLocal = searchLocal;
            this.searchPeers = searchPeers;
        }

        /** Continue this query with its original weights. Local evidence can seed an authorized combined search. */
        public Run enrich(final Scope requestedScope, final int budgetMillis, final int maxCollected) {
            return enrich(requestedScope, budgetMillis, maxCollected, true, this.limits);
        }

        synchronized Run enrich(final Scope requestedScope, final int budgetMillis, final int maxCollected, final boolean allowPeers, final Limits requestedLimits) {
            if (budgetMillis < 1 || maxCollected < 1) throw new IllegalArgumentException("Expected positive search limits");
            if (requestedScope != this.scope && !(this.scope == Scope.LOCAL && requestedScope == Scope.COMBINED && dht != null)) {
                throw new IllegalArgumentException("Incompatible search scope");
            }
            if (running() && requestedScope == this.scope) return this;
            final Snapshot previous = snapshot();
            final boolean collect = previous.hits().size() < maxCollected;
            final Set<String> remoteOnly = new HashSet<>();
            if (requestedScope == Scope.COMBINED && solr instanceof LocalIndex) {
                for (final RankedHit hit : previous.hits()) {
                    if (!SearchCandidate.Source.LOCAL_SOLR.equals(hit.source())) remoteOnly.add(hit.document().urlHash());
                }
            }
            Report local = null;
            for (final Report report : previous.reports()) {
                if (report.stage() != Stage.SOLR) continue;
                final boolean enough = solr instanceof PagedLocalIndex ? this.nextLocal >= requestedLimits.solrRows()
                        : report.outcome() == Outcome.LIMITED && (long) report.admitted() + report.skipped() >= requestedLimits.solrRows();
                if (report.outcome() == Outcome.COMPLETE || enough) local = report;
            }
            final boolean searchLocal = collect && requestedScope != Scope.DHT && local == null;
            final boolean searchPeers = collect && allowPeers && requestedScope != Scope.LOCAL;
            if (!searchLocal && !searchPeers && remoteOnly.isEmpty()) return this;
            return schedule(new Run(this.query, requestedScope, this.ranker, requestedLimits, System.nanoTime(), budgetMillis,
                    this, local, remoteOnly, searchLocal, searchPeers, false));
        }

        synchronized Run nextPage(final long revision, final boolean allowPeers, final int budgetMillis) {
            final Snapshot current = snapshot();
            if (current.revision() != revision || !current.hasMore()) return this;
            final boolean peers = allowPeers && !this.unasked.isEmpty();
            if (!this.moreLocal && !peers) return this;
            final Report local = this.moreLocal ? null : current.reports().stream().filter(r -> r.stage() == Stage.SOLR).findFirst().orElse(null);
            return schedule(new Run(this.query, this.scope, this.ranker, defaultLimits, System.nanoTime(), budgetMillis,
                    this, local, Set.of(), this.moreLocal, peers, true));
        }

        private void execute() {
            try {
                final Job<SolrRetrieval.Result> local = !this.searchLocal ? null : submit(Stage.SOLR, null, this.deadline,
                        ms -> solr instanceof PagedLocalIndex index ? index.search(query, localStart, localRows, ms) : solr.search(query, localRows, ms),
                        r -> new Batch(r.candidates(), r.partial() || r.totalMatches() > localStart + (long) r.candidates().size() + r.skippedRows()
                                || (!r.exactTotal() && localRows > 0 && r.candidates().size() + r.skippedRows() == localRows)
                                        ? Outcome.LIMITED : Outcome.COMPLETE, r.totalMatches(), r.exactTotal(), r.skippedRows()));
                final Job<SolrRetrieval.Result> refresh = this.refreshHashes.isEmpty() ? null : submit(Stage.SOLR_REFRESH, null, this.deadline,
                        ms -> ((LocalIndex) solr).matchHashes(query, this.refreshHashes, ms),
                        r -> new Batch(r.candidates(), r.partial() ? Outcome.TIMED_OUT : Outcome.COMPLETE,
                                r.totalMatches(), r.exactTotal(), r.skippedRows()));
                if (this.searchPeers) {
                    final List<Job<SolrRetrieval.Result>> extra = new ArrayList<>();
                    final List<Request> routes = plan(Stage.ROUTING, this.deadline, limits.primaryRequests(),
                            ms -> nextPage ? unasked : dht.primaryCandidates(query, limits.primaryRequests()));
                    final int dhtCount = routes == null ? 0 : routes.size();
                    int partitions = dhtCount;
                    if (!nextPage && scope == Scope.COMBINED && remoteSolr != null && limits.remoteSolrRequests() > 0) {
                        final Set<String> omit = new HashSet<>();
                        if (routes != null) for (final Request route : routes) omit.add(route.peerHash());
                        final var planning = submit(Stage.REMOTE_SOLR_ROUTING, null, this.deadline,
                                ms -> remoteSolr.plan(query, omit, limits.remoteSolrRequests()), targets -> PLANNED);
                        awaitJobs(List.of(planning), this.deadline);
                        if (planning.result != null) {
                            final int total = dhtCount + planning.result.size();
                            partitions = total;
                            for (final var target : planning.result) {
                                extra.add(submit(Stage.REMOTE_SOLR, target.peerHash(), query.positiveTerms(), this.deadline,
                                        ms -> remoteSolr.fetch(query, target, limits.peerRows(), ms, total),
                                        r -> new Batch(r.candidates(), r.partial() ? Outcome.TIMED_OUT :
                                                r.totalMatches() > (long) r.candidates().size() + r.skippedRows() ? Outcome.LIMITED : Outcome.COMPLETE,
                                                r.totalMatches(), r.exactTotal(), r.skippedRows())));
                            }
                        }
                    }
                    if (dhtCount > 0) {
                        final boolean secondary = limits.secondaryRequests() > 0 && query.positiveTerms().size() > 1
                                && DHTRetrieval.branches(query).stream().anyMatch(b -> b.words().size() > 1);
                        final boolean abstracts = limits.abstractRequests() > 0;
                        // Give slow primary peers the whole budget for a single wave. For intersections,
                        // reserve the final quarter for metadata and a quarter for missing term abstracts.
                        final long abstractEnd = this.start + this.budget * 3 / 4;
                        final long primaryEnd = !secondary ? this.deadline : abstracts ? this.start + this.budget / 2 : abstractEnd;
                        final int total = partitions;
                        final List<Reply> replies = fetchWave(routes.stream().map(r -> r.forWave(total)).toList(), primaryEnd);
                        if (secondary && abstracts && running()) {
                            final List<Request> discovery = plan(Stage.ABSTRACT_ROUTING, abstractEnd, limits.abstractRequests(), ms -> {
                                final List<Request> planned = dht.plan(query, Phase.ABSTRACT, limits.abstractRequests(), List.copyOf(replies));
                                if (!routes.isEmpty() && planned.stream().anyMatch(r -> r.scheme != routes.get(0).scheme)) {
                                    throw new IOException("DHT network changed during abstract routing");
                                }
                                return planned;
                            });
                            if (discovery != null) replies.addAll(fetchWave(discovery, abstractEnd));
                        }
                        if (secondary && running() && replies.stream().anyMatch(r -> !r.postings().isEmpty())) {
                            final List<Request> follow = plan(Stage.FOLLOW_UP_ROUTING, this.deadline, limits.secondaryRequests(),
                                    ms -> DHTRetrieval.followUp(replies, limits.secondaryRequests(), limits.peerRows()));
                            if (follow != null) fetchWave(follow, this.deadline);
                        }
                    }
                    awaitJobs(extra, this.deadline);
                }
                if (local != null) awaitJobs(List.of(local), this.deadline);
                if (refresh != null) awaitJobs(List.of(refresh), this.deadline);
                synchronized (this) {
                    if (running()) finish(State.FINISHED);
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                cancel();
                synchronized (this) {
                    for (final Job<?> job : this.jobs) job.result = null; // Release discovery postings and source batches.
                }
            }
        }

        private List<Request> plan(final Stage stage, final long cutoff, final int maxRequests, final Work<List<Request>> work)
                throws InterruptedException {
            final Job<List<Request>> job = submit(stage, null, cutoff, work, routes -> routes.size() <= maxRequests
                    ? PLANNED : new Batch(List.of(), Outcome.LIMITED, -1, false, 0));
            awaitJobs(List.of(job), cutoff);
            final List<Request> routes = job.result;
            if (routes == null) return null;
            final int count = Math.min(routes.size(), maxRequests);
            if (stage == Stage.ROUTING) {
                synchronized (this) {
                    if (!running()) return null;
                    this.unasked = List.copyOf(routes.subList(count, routes.size()));
                }
            }
            return routes.subList(0, count);
        }

        private List<Reply> fetchWave(final List<Request> routes, final long cutoff) throws InterruptedException {
            final List<Job<Reply>> group = new ArrayList<>(routes.size());
            for (final Request r : routes) {
                if (!running()) break;
                final Stage stage = switch (r.phase()) {
                    case PRIMARY -> Stage.PRIMARY;
                    case ABSTRACT -> Stage.ABSTRACT;
                    case SECONDARY -> Stage.SECONDARY;
                };
                group.add(submit(stage, r, cutoff, ms -> dht.fetch(r, limits.peerRows(), ms), reply -> new Batch(
                        reply.candidates(), reply.timedOut() ? Outcome.TIMED_OUT : reply.truncated() ? Outcome.LIMITED : Outcome.COMPLETE,
                        reply.peerMatches(), false, reply.skippedRows())));
            }
            awaitJobs(group, cutoff);
            final List<Reply> replies = new ArrayList<>();
            for (final Job<Reply> job : group) if (job.result != null) replies.add(job.result);
            return replies;
        }

        private <T> Job<T> submit(final Stage stage, final Request request, final long cutoff,
                final Work<T> work, final Function<T, Batch> decode) {
            return submit(stage, request == null ? null : request.peerHash(), request == null ? List.of() : request.terms(),
                    cutoff, work, decode);
        }

        private synchronized <T> Job<T> submit(final Stage stage, final String peerHash, final List<String> terms, final long cutoff,
                final Work<T> work, final Function<T, Batch> decode) {
            final Job<T> job = new Job<>(stage, peerHash, terms);
            if (!running()) return job;
            this.jobs.add(job);
            if (System.nanoTime() - cutoff >= 0) {
                stopJob(job, Outcome.TIMED_OUT);
                return job;
            }
            try {
                job.future = new FutureTask<>(() -> {
                    try {
                        final int ms = (int) TimeUnit.NANOSECONDS.toMillis(cutoff - System.nanoTime());
                        if (ms < 1) throw new SocketTimeoutException("Collection budget exhausted");
                        final T value = work.execute(ms);
                        final Batch batch = decode.apply(value);
                        synchronized (this) {
                            if (job.report != null || !running()) return;
                            if (System.nanoTime() - cutoff >= 0) {
                                stopJob(job, Outcome.TIMED_OUT);
                            } else {
                                job.result = value;
                                final int limit = switch (stage) {
                                    case SOLR -> localRows;
                                    case SOLR_REFRESH -> this.refreshHashes.size();
                                    default -> limits.peerRows();
                                };
                                final int count = Math.min(limit, batch.candidates().size());
                                this.candidates.addAll(batch.candidates().subList(0, count));
                                final Outcome outcome = count < batch.candidates().size() && batch.outcome() == Outcome.COMPLETE
                                        ? Outcome.LIMITED : batch.outcome();
                                if (stage == Stage.SOLR && solr instanceof PagedLocalIndex && value instanceof SolrRetrieval.Result page) {
                                    // A timed-out Solr response need not be a prefix of the complete result set.
                                    if (!page.partial()) this.nextLocal = localStart + count + page.skippedRows();
                                    this.moreLocal = outcome == Outcome.LIMITED && defaultLimits.solrRows() > 0;
                                }
                                record(job, outcome, count, batch.matches(), batch.exact(), batch.skipped(), null);
                            }
                        }
                    } catch (final Exception | AssertionError e) {
                        synchronized (this) {
                            if (job.report != null || !running()) return;
                            final Outcome outcome = e instanceof SocketTimeoutException || System.nanoTime() - cutoff >= 0
                                    ? Outcome.TIMED_OUT : e instanceof UnsupportedOperationException ? Outcome.UNSUPPORTED : Outcome.FAILED;
                            record(job, outcome, 0, -1, false, 0, e.toString());
                        }
                    }
                }, null);
                (stage.local() ? solrWorkers : peerWorkers).execute(job.future);
                if (peerHash != null) {
                    this.revision++;
                    notifyAll();
                }
            } catch (final RejectedExecutionException e) {
                record(job, Outcome.FAILED, 0, -1, false, 0, e.toString());
            }
            return job;
        }

        private synchronized void awaitJobs(final List<? extends Job<?>> group, final long cutoff) throws InterruptedException {
            for (final Job<?> job : group) {
                while (job.report == null && running()) {
                    final long left = cutoff - System.nanoTime();
                    if (left <= 0) {
                        stopJob(job, Outcome.TIMED_OUT);
                        break;
                    }
                    TimeUnit.NANOSECONDS.timedWait(this, left);
                }
            }
        }

        // Caller holds the run lock for each transition. A worker that ignores interruption can
        // finish its I/O, but cannot admit a late batch or overwrite its terminal report.
        private void record(final Job<?> job, final Outcome outcome, final int admitted, final long matches,
                final boolean exact, final int skipped, final String detail) {
            job.report = new Report(job.stage, job.peerHash, job.terms, outcome, admitted, matches, exact, skipped, detail);
            this.revision++;
            notifyAll();
        }

        private void stopJob(final Job<?> job, final Outcome outcome) {
            record(job, outcome, 0, -1, false, 0, null);
            if (job.future != null) {
                job.future.cancel(true);
                (job.stage.local() ? solrWorkers : peerWorkers).remove(job.future);
            }
        }

        private synchronized boolean running() {
            if (this.state == State.RUNNING && System.nanoTime() - this.deadline >= 0) finish(State.TIMED_OUT);
            return this.state == State.RUNNING;
        }

        private void finish(final State terminal) {
            this.state = terminal;
            for (final Job<?> job : this.jobs) {
                if (job.report == null) stopJob(job, terminal == State.TIMED_OUT ? Outcome.TIMED_OUT : Outcome.CANCELLED);
            }
            synchronized (SearchExecution.this) {
                coordinators.remove(this.coordinator);
                this.coordinator = null;
                active.remove(this);
            }
            this.revision++;
            notifyAll();
        }

        /** Stop admission immediately. Previously admitted results remain readable. */
        public synchronized void cancel() {
            if (running()) finish(State.CANCELLED);
        }

        /** Rank the current batch of evidence without holding the admission lock or issuing I/O. */
        public Snapshot snapshot() {
            final List<SearchCandidate> rows;
            final List<RankedHit> previous;
            final List<Report> reports = new ArrayList<>();
            final Set<String> pendingPeers = new LinkedHashSet<>();
            final State captured;
            final int offset, remaining;
            final boolean more;
            final long version;
            synchronized (this) {
                running();
                version = this.revision;
                if (this.cached != null && this.cached.revision() == version) return this.cached;
                rows = List.copyOf(this.candidates);
                previous = this.previousHits;
                if (this.previousSolr != null) reports.add(this.previousSolr);
                for (final Job<?> job : this.jobs) {
                    if (job.report != null) reports.add(job.report);
                    else if (job.peerHash != null) pendingPeers.add(job.peerHash);
                }
                captured = this.state;
                offset = this.nextLocal;
                remaining = this.unasked.size();
                more = this.moreLocal;
            }
            final Snapshot result = new Snapshot(version, captured, rows.isEmpty() ? previous : this.ranker.rank(previous, rows),
                    reports, List.copyOf(pendingPeers), offset, more, remaining);
            synchronized (this) {
                if (version == this.revision) {
                    this.cached = result;
                    if (captured != State.RUNNING) {
                        this.candidates.clear();
                        this.previousHits = List.of();
                    }
                }
            }
            return result;
        }

        /** Wait for the first admitted hits, completion, or the caller's latency budget in milliseconds. */
        public Snapshot awaitFirst(final int waitMillis) throws InterruptedException {
            return awaitWhile(() -> this.previousHits.isEmpty() && this.candidates.isEmpty(), waitMillis);
        }

        /** Wait for peer scheduling, a source outcome or completion, up to the caller's wait in milliseconds. */
        public Snapshot awaitUpdate(final long afterRevision, final int waitMillis) throws InterruptedException {
            return awaitWhile(() -> this.revision <= afterRevision, waitMillis);
        }

        /** Wait until all stages settle, the run is cancelled, or the collection budget expires. */
        public Snapshot awaitFinal() throws InterruptedException {
            return awaitFinal(Integer.MAX_VALUE);
        }

        public Snapshot awaitFinal(final int waitMillis) throws InterruptedException {
            return awaitWhile(() -> true, waitMillis);
        }

        public Limits limits() {
            return this.limits;
        }

        private Snapshot awaitWhile(final BooleanSupplier waiting, final int waitMillis) throws InterruptedException {
            if (waitMillis < 0) throw new IllegalArgumentException("Negative wait");
            final long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
            synchronized (this) {
                while (running() && waiting.getAsBoolean()) {
                    final long now = System.nanoTime();
                    final long left = Math.min(end - now, this.deadline - now);
                    if (left <= 0) break;
                    TimeUnit.NANOSECONDS.timedWait(this, left);
                }
            }
            return snapshot();
        }
    }

    @Override
    public void close() {
        final List<Run> runs;
        synchronized (this) {
            this.closed = true;
            runs = List.copyOf(this.active);
        }
        for (final Run run : runs) run.cancel();
        this.coordinators.shutdownNow();
        this.solrWorkers.shutdownNow();
        this.peerWorkers.shutdownNow();
    }
}
