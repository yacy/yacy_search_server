/**
 *  SearchRanker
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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

import net.yacy.ir.SearchCandidate.Document;
import net.yacy.ir.SearchCandidate.Match;
import net.yacy.ir.SearchCandidate.Source;
import net.yacy.ir.SearchCandidate.TermEvidence;
import net.yacy.ir.SearchQuery.Field;
import net.yacy.ir.SearchQuery.Occurrence;

/**
 * Shared relevance scoring for an already admitted Solr/DHT shortlist. Construct one ranker per
 * query and reuse it to rank successive collections of observations as more sources finish.
 * The default constructor gives every distinct positive word a coefficient of 1.
 */
public final class SearchRanker {
    /**
     * Supplies coefficients keyed by normalized positive word. Called once at construction,
     * so a provider can select a dictionary using the explicit query language and resolve all
     * words from one release. Omitted words receive weight 1. Coefficients must be finite and
     * nonnegative. A zero weight ignores the word during ranking. The provider owns
     * conversion of any reference document frequency into a coefficient.
     */
    @FunctionalInterface
    public interface TermWeightProvider {
        Map<String, Double> weights(SearchQuery query);
    }

    /**
     * Metadata, score and row identity from one observation. The sources list contains
     * all distinct contributors in stable order. Their number has no effect on relevance.
     */
    public record RankedHit(Document document, double score, Source source, int sourceOrdinal, List<Source> sources,
            int measuredFields, int unscopedCounts, int partialMatches) {
        public RankedHit {
            sources = List.copyOf(sources);
        }
        public RankedHit(final Document document, final double score, final Source source, final int sourceOrdinal, final List<Source> sources) {
            this(document, score, source, sourceOrdinal, sources, 0, 0, 0);
        }
    }

    private record Term(int ordinal, double weight, EnumSet<Field> fields) { }

    private static final Comparator<Source> SOURCE_ORDER = Comparator.comparing(Source::backend)
            .thenComparing(Source::peerHash, Comparator.nullsLast(Comparator.naturalOrder()));

    // Source row numbers can recur across requests to the same peer. Resolve those ties from
    // the actual metadata and score so arrival order cannot change the published hit.
    private static final Comparator<Document> DOCUMENT_ORDER = Comparator
            .comparing(Document::modified, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(d -> d.url() == null ? null : d.url().toString(), Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(Document::title, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(Document::language, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(Document::bodyLength, Comparator.nullsLast(Comparator.naturalOrder()));

    private static final Comparator<RankedHit> COPY_ORDER = Comparator
            .comparing((RankedHit h) -> !Source.LOCAL_SOLR.equals(h.source()))
            .thenComparing(Comparator.comparingInt(RankedHit::measuredFields).reversed())
            .thenComparing(Comparator.comparingInt(RankedHit::unscopedCounts).reversed())
            .thenComparing(Comparator.comparingInt(RankedHit::partialMatches).reversed())
            .thenComparing(h -> h.document().url() == null)
            .thenComparing(RankedHit::source, SOURCE_ORDER)
            .thenComparingInt(RankedHit::sourceOrdinal)
            .thenComparing(RankedHit::document, DOCUMENT_ORDER)
            .thenComparing(Comparator.comparingDouble(RankedHit::score).reversed())
            .thenComparing(h -> h.document().display(), SearchRanker::compareDisplay);

    /** The final tie can have identical ranking evidence but different metadata from the same peer. */
    private static int compareDisplay(final SearchCandidate.Display a, final SearchCandidate.Display b) {
        if (a == b) return 0;
        int c = a.snippet().compareTo(b.snippet());
        if (c == 0) c = a.passage().compareTo(b.passage());
        if (c == 0) c = a.mime().compareTo(b.mime());
        if (c == 0) c = Comparator.nullsLast(Long::compareTo).compare(a.bytes(), b.bytes());
        if (c == 0) c = a.coordinates().compareTo(b.coordinates());
        if (c == 0) c = compareLabels(a.media(), b.media());
        // Display owns an immutable map in navigator-name order.
        final var left = a.facets().entrySet().iterator();
        final var right = b.facets().entrySet().iterator();
        while (c == 0 && left.hasNext() && right.hasNext()) {
            final var l = left.next();
            final var r = right.next();
            c = l.getKey().compareTo(r.getKey());
            if (c == 0) c = compareLabels(l.getValue(), r.getValue());
        }
        return c == 0 ? Integer.compare(a.facets().size(), b.facets().size()) : c;
    }

    private static int compareLabels(final List<String> a, final List<String> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            final int c = a.get(i).compareTo(b.get(i));
            if (c != 0) return c;
        }
        return Integer.compare(a.size(), b.size());
    }

    private final SearchQuery query;
    private final List<Term> terms;

    public SearchRanker(final SearchQuery query) {
        this(query, q -> Map.of());
    }

    public SearchRanker(final SearchQuery query, final TermWeightProvider provider) {
        this.query = Objects.requireNonNull(query);
        final Map<String, Double> weights = Objects.requireNonNull(provider.weights(query));
        final Map<String, EnumSet<Field>> fieldsByWord = new LinkedHashMap<>();
        for (final SearchQuery.Clause clause : query.clauses()) {
            if (clause.occurrence() == Occurrence.EXCLUDED) continue;
            for (final String word : clause.words()) {
                final EnumSet<Field> fields = fieldsByWord.computeIfAbsent(word, w -> EnumSet.noneOf(Field.class));
                if (clause.field() == Field.ANY) fields.addAll(EnumSet.allOf(Field.class));
                else fields.add(clause.field());
            }
        }

        final List<Term> prepared = new ArrayList<>(fieldsByWord.size());
        double upperBound = 0;
        for (final var entry : fieldsByWord.entrySet()) {
            final String word = entry.getKey();
            final Double weight = weights.getOrDefault(word, 1.0);
            if (weight == null || !Double.isFinite(weight) || weight < 0) {
                throw new IllegalArgumentException("Invalid term weight for " + word);
            }
            if (weight == 0) continue;
            final EnumSet<Field> fields = entry.getValue();
            // Title has weight 2, body and URL each have weight 1. ANY can overlap all three.
            final int maxStrength = (fields.contains(Field.TITLE) ? 2 : 0) + (fields.contains(Field.BODY) ? 1 : 0)
                    + (fields.contains(Field.URL) ? 1 : 0);
            upperBound += weight * maxStrength;
            prepared.add(new Term(query.termOrdinal(word), weight, fields));
        }
        if (!Double.isFinite(upperBound)) throw new IllegalArgumentException("Term weights exceed the finite score range");
        this.terms = List.copyOf(prepared);
    }

    /**
     * For each positive word, multiply its coefficient by the sum of the allowed field signals.
     * Title contributes twice the signal of body or URL. Each field saturates as n / (n + 1).
     * A confirmed match with no exact count uses its observed lower bound (at least one).
     * Unknown and known-absent matches contribute zero. For an unrestricted word, a single-term
     * unscoped posting can supply a stronger signal, but cannot add to overlapping field counts.
     * Joined multi-word statistics and source shortlist scores do not enter this calculation.
     */
    public double score(final SearchCandidate candidate) {
        return evaluate(candidate).score();
    }

    private RankedHit evaluate(final SearchCandidate candidate) {
        if (candidate.query() != this.query) throw new IllegalArgumentException("Candidate belongs to another query");
        double score = 0;
        int measuredFields = 0;
        int unscopedCounts = 0;
        int partialMatches = 0;
        for (final Term term : this.terms) {
            double located = 0;
            double unscoped = 0;
            boolean missingField = false;
            for (final Field field : term.fields()) {
                if (field == Field.ANY) continue;
                final TermEvidence evidence = candidate.evidence(term.ordinal(), field);
                if (evidence.count() == null) {
                    missingField = true;
                    if (evidence.match() == Match.PRESENT) partialMatches++;
                } else {
                    measuredFields++;
                }
                located += (field == Field.TITLE ? 2 : 1) * strength(evidence);
            }
            if (term.fields().contains(Field.ANY)) {
                final TermEvidence any = candidate.evidence(term.ordinal(), Field.ANY);
                unscoped = strength(any);
                if (missingField) {
                    if (any.count() != null) unscopedCounts++;
                    else if (any.match() == Match.PRESENT) partialMatches++;
                }
            }
            score += term.weight() * Math.max(located, unscoped);
        }
        return new RankedHit(candidate.document(), score, candidate.source(), candidate.sourceOrdinal(),
                List.of(candidate.source()), measuredFields, unscopedCounts, partialMatches);
    }

    private static double strength(final TermEvidence evidence) {
        if (evidence.match() != Match.PRESENT) return 0;
        final int count = evidence.count() == null ? Math.max(1, evidence.positions().size()) : evidence.count();
        return count / (count + 1.0);
    }

    /**
     * Return one hit per YaCy URL hash. A matching local document supplies the complete
     * version and score. Among replicas of the same backend, prefer better field evidence.
     * Equal final scores sort by URL hash. Re-ranking leaves previously returned lists intact.
     */
    public List<RankedHit> rank(final Iterable<SearchCandidate> candidates) {
        return rank(List.of(), candidates);
    }

    /** Previously ranked hits from this ranker retain exactly the evidence needed to choose a winning copy. */
    List<RankedHit> rank(final List<RankedHit> previous, final Iterable<SearchCandidate> candidates) {
        final Map<String, RankedHit> byHash = new HashMap<>();
        for (final RankedHit hit : previous) byHash.put(hit.document().urlHash(), hit);
        for (final SearchCandidate candidate : candidates) {
            final RankedHit hit = evaluate(candidate);
            final String hash = hit.document().urlHash();
            final RankedHit old = byHash.putIfAbsent(hash, hit);
            if (old == null) continue;
            final RankedHit best = COPY_ORDER.compare(hit, old) < 0 ? hit : old;
            List<Source> sources = old.sources();
            if (!sources.contains(hit.source())) {
                final TreeSet<Source> union = new TreeSet<>(SOURCE_ORDER);
                union.addAll(sources);
                union.add(hit.source());
                sources = List.copyOf(union);
            }
            if (best != old || sources != old.sources()) byHash.put(hash, new RankedHit(best.document(), best.score(),
                    best.source(), best.sourceOrdinal(), sources, best.measuredFields(), best.unscopedCounts(), best.partialMatches()));
        }
        final List<RankedHit> hits = new ArrayList<>(byHash.values());
        hits.sort(Comparator.comparingDouble(RankedHit::score).reversed().thenComparing(hit -> hit.document().urlHash()));
        return List.copyOf(hits);
    }
}
