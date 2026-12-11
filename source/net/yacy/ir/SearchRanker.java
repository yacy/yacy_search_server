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
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    // Common boundary between a page heading and its site name, e.g. "Freie Software – Wikipedia".
    private static final Pattern TITLE_SUFFIX = Pattern.compile("\\s+[-–—]\\s+|\\|");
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

    /** The observed signals from the winning document. A null gap means no common window was observed. */
    public record Ranking(int coveredTerms, int titleTerms, boolean exactTitle, Integer extraWords, double frequencyScore) { }

    /**
     * Metadata, score and row identity from one observation. The sources list contains
     * all distinct contributors in stable order. Their number has no effect on relevance.
     */
    public record RankedHit(Document document, double score, Source source, int sourceOrdinal, List<Source> sources,
            int measuredFields, int unscopedCounts, int partialMatches, Ranking ranking) {
        public RankedHit {
            sources = List.copyOf(sources);
            Objects.requireNonNull(ranking);
        }
        public RankedHit(final Document document, final double score, final Source source, final int sourceOrdinal,
                final List<Source> sources, final int measuredFields, final int unscopedCounts, final int partialMatches) {
            this(document, score, source, sourceOrdinal, sources, measuredFields, unscopedCounts, partialMatches,
                    new Ranking(0, 0, false, null, score));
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
            .thenComparing(Comparator.comparingDouble(RankedHit::score).reversed())
            .thenComparing(h -> h.document().url() == null)
            .thenComparing(RankedHit::source, SOURCE_ORDER)
            .thenComparingInt(RankedHit::sourceOrdinal)
            .thenComparing(RankedHit::document, DOCUMENT_ORDER)
            .thenComparing(h -> h.ranking().extraWords(), Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparingDouble(h -> h.ranking().frequencyScore())
            .thenComparing(h -> h.document().display(), SearchRanker::compareDisplay);

    /** The final tie can have identical ranking evidence but different metadata from the same peer. */
    private static int compareDisplay(final SearchCandidate.Display a, final SearchCandidate.Display b) {
        if (a == b) return 0;
        int c = a.snippet().compareTo(b.snippet());
        if (c == 0) c = a.passage().compareTo(b.passage());
        if (c == 0) c = a.resultPassage().compareTo(b.resultPassage());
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
    private final double maxFrequencyScore;
    private final List<String> titleSequence;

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
        this.maxFrequencyScore = upperBound;
        final List<String> sequence = new ArrayList<>();
        for (final var clause : query.clauses()) {
            if (clause.occurrence() == Occurrence.EXCLUDED) continue;
            for (final String word : clause.words()) {
                if (weights.getOrDefault(word, 1.0) > 0) sequence.add(word);
            }
        }
        this.titleSequence = List.copyOf(sequence);
    }

    /**
     * For each positive word, multiply its coefficient by the sum of the allowed field signals.
     * Title contributes twice the signal of body or URL. Each field saturates as n / (n + 1).
     * A confirmed match with no exact count uses its observed lower bound (at least one).
     * Unknown and known-absent matches contribute zero. For an unrestricted word, a single-term
     * unscoped posting can supply a stronger signal, but cannot add to overlapping field counts.
     * For multiple terms, coverage comes first, then title coverage. Within those tiers use
     * the closest evidenced window and the weighted frequency score. Neither depends on
     * which other candidates have arrived. Joined statistics never become per-term counts.
     */
    public double score(final SearchCandidate candidate) {
        return evaluate(candidate).score();
    }

    private RankedHit evaluate(final SearchCandidate candidate) {
        if (candidate.query() != this.query) throw new IllegalArgumentException("Candidate belongs to another query");
        double frequency = 0;
        int covered = 0, inTitle = 0;
        final BitSet visibleTitle = new BitSet(this.query.terms().size());
        boolean exactTitle = false;
        final String title = candidate.document().title();
        if (title != null && title.length() <= SearchCandidate.MAX_FIELD_CHARS && !this.terms.isEmpty()) {
            final String lower = title.toLowerCase(Locale.ROOT);
            final Matcher suffix = TITLE_SUFFIX.matcher(lower);
            final int headingEnd = suffix.find() ? suffix.start() : lower.length();
            final Matcher tokens = SearchQuery.wordMatcher(lower);
            int headingWords = 0;
            boolean same = true;
            while (tokens.find()) {
                final String word = tokens.group();
                final int ordinal = this.query.findTermOrdinal(word);
                if (ordinal >= 0) visibleTitle.set(ordinal);
                if (tokens.start() < headingEnd) {
                    same &= headingWords < this.titleSequence.size() && word.equals(this.titleSequence.get(headingWords));
                    headingWords++;
                }
            }
            exactTitle = same && headingWords == this.titleSequence.size();
        }
        int measuredFields = 0;
        int unscopedCounts = 0;
        int partialMatches = 0;
        for (final Term term : this.terms) {
            double located = 0;
            double unscoped = 0;
            boolean missingField = false;
            final boolean titleMatch = term.fields().contains(Field.TITLE) && visibleTitle.get(term.ordinal());
            if (titleMatch) inTitle++;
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
                // Membership in a conjunction proves coverage, without giving each word a TF.
                if (this.terms.size() == 1 || any.count() != null) unscoped = strength(any);
                if (titleMatch || located > 0 || any.match() == Match.PRESENT) covered++;
                if (missingField) {
                    if (any.count() != null) unscopedCounts++;
                    else if (any.match() == Match.PRESENT) partialMatches++;
                }
            } else if (titleMatch || located > 0) covered++;
            frequency += term.weight() * Math.max(located, unscoped);
        }
        double score = frequency;
        Integer extraWords = null;
        final int n = this.terms.size();
        exactTitle &= inTitle == n;
        if (n > 1) {
            if (covered == n) {
                final int[] cursor = new int[n];
                fields: for (final Field field : Field.values()) {
                    Arrays.fill(cursor, 0);
                    // Minimum range covering one position from every sorted list. Only advancing
                    // the leftmost term can shrink it. Normally the field scan retained one best window.
                    while (true) {
                        int left = -1, min = Integer.MAX_VALUE, max = 0;
                        for (int i = 0; i < n; i++) {
                            final Term term = this.terms.get(i);
                            final List<Integer> positions = candidate.evidence(term.ordinal(), field).positions();
                            if (!term.fields().contains(field) || cursor[i] == positions.size()) continue fields;
                            final int p = positions.get(cursor[i]);
                            if (left < 0 || p < min) { left = i; min = p; }
                            max = Math.max(max, p);
                        }
                        final int gap = Math.max(0, max - min - (n - 1));
                        if (extraWords == null || gap < extraWords) extraWords = gap;
                        if (gap == 0) break fields;
                        cursor[left]++;
                    }
                }
            }
            final double proximity = extraWords == null ? 0 : 1 / (1.0 + extraWords);
            score = covered * (n + 1.0) + inTitle + (exactTitle ? 1 : 0) + 0.5 * (proximity + frequency / this.maxFrequencyScore);
        }
        return new RankedHit(candidate.document(), score, candidate.source(), candidate.sourceOrdinal(),
                List.of(candidate.source()), measuredFields, unscopedCounts, partialMatches, new Ranking(covered, inTitle, exactTitle, extraWords, frequency));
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
                    best.source(), best.sourceOrdinal(), sources, best.measuredFields(), best.unscopedCounts(), best.partialMatches(),
                    best.ranking()));
        }
        final List<RankedHit> hits = new ArrayList<>(byHash.values());
        hits.sort(Comparator.comparingDouble(RankedHit::score).reversed().thenComparing(hit -> hit.document().urlHash()));
        return List.copyOf(hits);
    }
}
