/**
 *  SearchCandidate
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

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.yacy.ir.SearchQuery.Field;

/**
 * One immutable observation of a URL for a particular query. Two sources may
 * return different versions of the same URL. Keep each candidate intact when
 * grouping by URL hash so replica counts or incompatible positions are never added.
 */
public final class SearchCandidate {
    
    static final int MAX_FIELD_CHARS = 128 * 1024;
    // YaCy uses " / " between snippets and "[..]" at an omission.
    static final Pattern PASSAGE_BREAK = Pattern.compile("\\s/\\s|\\[\\.{2,}\\]|\\.{2,}|…|\\R");
    private static final Pattern YACY_HASH = Pattern.compile("[A-Za-z0-9_-]{12}");

    public enum Backend { LOCAL_SOLR, REMOTE_DHT, REMOTE_SOLR }
    public enum Match { UNKNOWN, PRESENT, ABSENT }

    /** Local Solr has no peer hash. Remote evidence identifies the responding YaCy peer. */
    public record Source(Backend backend, String peerHash) {
        public static final Source LOCAL_SOLR = new Source(Backend.LOCAL_SOLR, null);

        public Source {
            Objects.requireNonNull(backend);
            if (backend != Backend.LOCAL_SOLR) {
                if (peerHash == null || !YACY_HASH.matcher(peerHash).matches()) {
                    throw new IllegalArgumentException("Expected a YaCy peer hash");
                }
            } else if (peerHash != null) {
                throw new IllegalArgumentException("Local Solr has no remote peer");
            }
        }
    }

    /** Display data from the winning document. Keep the short summary, longer feed passage and query-specific result passage. */
    public record Display(String snippet, String mime, Long bytes, String coordinates,
            Map<String, List<String>> facets, List<String> media, String passage, String resultPassage) {
        public static final Display EMPTY = new Display("", "", null, "", Map.of(), List.of());

        public Display(final String snippet, final String mime, final Long bytes, final String coordinates,
                final Map<String, List<String>> facets, final List<String> media) {
            this(snippet, mime, bytes, coordinates, facets, media, "");
        }

        public Display(final String snippet, final String mime, final Long bytes, final String coordinates,
                final Map<String, List<String>> facets, final List<String> media, final String passage) {
            this(snippet, mime, bytes, coordinates, facets, media, passage, snippet);
        }

        public Display {
            Objects.requireNonNull(resultPassage);
            Objects.requireNonNull(passage);
            Objects.requireNonNull(snippet);
            Objects.requireNonNull(mime);
            Objects.requireNonNull(coordinates);
            final var copy = new java.util.TreeMap<String, List<String>>();
            facets.forEach((key, values) -> copy.put(key, List.copyOf(values)));
            facets = Collections.unmodifiableMap(copy);
            media = List.copyOf(media);
        }
    }

    /** Only the hash is required. Unknown title, URL, language, indexed word count and date are null. */
    public record Document(String urlHash, URI url, String title, String language, Integer bodyLength, Instant modified, Display display) {
        public Document(final String urlHash, final URI url, final String title, final String language,
                final Integer bodyLength, final Instant modified) {
            this(urlHash, url, title, language, bodyLength, modified, Display.EMPTY);
        }

        public Document {
            Objects.requireNonNull(display);
            if (!YACY_HASH.matcher(urlHash).matches()) throw new IllegalArgumentException("Expected a YaCy URL hash");
            if (url != null && !url.isAbsolute()) throw new IllegalArgumentException("Expected an absolute URL");
            if (bodyLength != null && bodyLength < 0) throw new IllegalArgumentException("Negative body length");
        }

        /** Fallback for an index entry or a peer posting without any displayable text. */
        public String metadataSummary() {
            final StringJoiner summary = new StringJoiner(" · ");
            final List<String> topics = this.display.facets().getOrDefault("topics", List.of());
            if (!topics.isEmpty()) summary.add(String.join(", ", topics));
            if (!this.display.mime().isBlank()) summary.add(this.display.mime());
            if (this.language != null && !this.language.isBlank()) summary.add(this.language);
            if (this.bodyLength != null && this.bodyLength > 0) summary.add(this.bodyLength + " words");
            return summary.toString();
        }
    }

    /**
     * Observed occurrences of one term in one field. Count is raw term frequency,
     * or null when unavailable. Positions are zero-based token offsets in that
     * field, sorted, distinct and possibly partial. Positions from different values must
     * never be combined. ANY positions, when supplied, belong to one continuous excerpt.
     * One supplied position does not establish a total count of one.
     */
    public record TermEvidence(Match match, Integer count, List<Integer> positions) {
        public static final TermEvidence UNKNOWN = new TermEvidence(Match.UNKNOWN, null, List.of());
        public static final TermEvidence PRESENT = new TermEvidence(Match.PRESENT, null, List.of());
        public static final TermEvidence ABSENT = new TermEvidence(Match.ABSENT, 0, List.of());

        public TermEvidence {
            Objects.requireNonNull(match);
            positions = List.copyOf(positions);
            if (match == Match.ABSENT && count == null) count = 0;
            if (count != null && (count < 0 || match != (count == 0 ? Match.ABSENT : Match.PRESENT))) {
                throw new IllegalArgumentException("Match and occurrence count disagree");
            }
            if (!positions.isEmpty() && (match != Match.PRESENT || (count != null && positions.size() > count))) {
                throw new IllegalArgumentException("Positions disagree with match or count");
            }
            int previous = -1;
            for (final int position : positions) {
                if (position <= previous) throw new IllegalArgumentException("Expected increasing nonnegative positions");
                previous = position;
            }
        }

        public static TermEvidence counted(final int count) {
            return count == 0 ? ABSENT : new TermEvidence(Match.PRESENT, count, List.of());
        }
    }

    /**
     * Values reported on a joined DHT reference for the query as a whole.
     * These have different semantics from individual term occurrences. The
     * adapter leaves unavailable values null.
     */
    public record JoinedReference(Integer hitCount, Double termFrequency, Integer wordDistance) {
        public JoinedReference {
            if (hitCount != null && hitCount < 0) throw new IllegalArgumentException("Negative joined hit count");
            if (termFrequency != null && (!Double.isFinite(termFrequency) || termFrequency < 0)) {
                throw new IllegalArgumentException("Invalid joined frequency");
            }
            if (wordDistance != null && wordDistance < 0) throw new IllegalArgumentException("Negative word distance");
        }
    }

    private final SearchQuery query;
    private final Document document;
    private final Source source;
    private final int sourceOrdinal;
    private final List<Map<Field, TermEvidence>> evidence;
    private final JoinedReference joinedReference;

    /**
     * The source ordinal is the zero-based row in the source shortlist. Supply
     * evidence keyed by normalized query word and field. ANY means the source
     * did not identify the field. Its counts may overlap specific fields.
     * A legacy multi-word response may supply only a joined reference and an
     * empty evidence map. Omitted observations stay unknown.
     */
    public SearchCandidate(final SearchQuery query, final Document document, final Source source, final int sourceOrdinal,
            final Map<String, ? extends Map<Field, TermEvidence>> evidence, final JoinedReference joinedReference) {
        this.query = Objects.requireNonNull(query);
        this.document = Objects.requireNonNull(document);
        this.source = Objects.requireNonNull(source);
        if (sourceOrdinal < 0) throw new IllegalArgumentException("Negative source ordinal");
        this.sourceOrdinal = sourceOrdinal;
        if (joinedReference != null && source.backend() != Backend.REMOTE_DHT) {
            throw new IllegalArgumentException("Only DHT responses carry joined references");
        }
        this.joinedReference = joinedReference;
        final List<Map<Field, TermEvidence>> unknown = Collections.nCopies(query.terms().size(), Map.of());
        if (evidence.isEmpty()) {
            this.evidence = unknown; // Constant space for a remote hit with no per-term information.
        } else {
            this.evidence = new ArrayList<>(unknown);
            for (final var entry : evidence.entrySet()) {
                this.evidence.set(query.termOrdinal(entry.getKey()), Map.copyOf(entry.getValue()));
            }
        }
    }

    public SearchQuery query() { return this.query; }
    public Document document() { return this.document; }
    public Source source() { return this.source; }
    public int sourceOrdinal() { return this.sourceOrdinal; }
    public JoinedReference joinedReference() { return this.joinedReference; }

    /** Reads evidence by query ordinal without a string lookup in the ranking loop. */
    public TermEvidence evidence(final int termOrdinal, final Field field) {
        return this.evidence.get(termOrdinal).getOrDefault(Objects.requireNonNull(field), TermEvidence.UNKNOWN);
    }

    /**
     * Count a complete field up to 128 Ki UTF-16 code units. Keep the positions of the tightest
     * window containing all positive words within a single value. Without such a window, only
     * a single-valued field has comparable first positions. ANY is a peer excerpt with positive
     * observations only: its length and counts say nothing about the complete document.
     */
    static void collectEvidence(final SearchQuery query, final Field field, final Collection<?> values,
            final Map<String, EnumMap<Field, TermEvidence>> evidence) {
        if (values == null || values.isEmpty() || query.terms().isEmpty()) return;
        int remaining = MAX_FIELD_CHARS;
        for (final Object value : values) {
            if (!(value instanceof final String text) || text.length() > remaining) return;
            remaining -= text.length();
        }
        final int[] counts = new int[query.terms().size()];
        final int[] first = new int[counts.length];
        final int positive = query.positiveTerms().size();
        final Map<Integer, Integer> window = positive > 1 ? new LinkedHashMap<>(positive, 0.75f, true) : Map.of();
        final int[] closest = positive > 1 ? new int[counts.length] : null;
        if (closest != null) Arrays.fill(closest, -1);
        int bestWidth = Integer.MAX_VALUE;
        for (final Object value : values) {
            if (positive > 1 && bestWidth > positive - 1) {
                window.clear();
                for (final String word : query.positiveTerms()) window.put(query.termOrdinal(word), -1);
            }
            final Matcher words = SearchQuery.wordMatcher((String) value);
            for (int position = 0; words.find(); position++) {
                final int term = query.findTermOrdinal(words.group());
                if (term < 0) continue;
                if (counts[term] == 0) first[term] = position;
                counts[term]++;
                if (positive > 1 && bestWidth > positive - 1 && window.replace(term, position) != null) {
                    // Access order puts the least recently seen word first. -1 means one is still missing.
                    final int left = window.entrySet().iterator().next().getValue();
                    if (left >= 0 && position - left < bestWidth) {
                        bestWidth = position - left;
                        window.forEach((ordinal, offset) -> closest[ordinal] = offset);
                    }
                }
            }
        }
        for (int i = 0; i < counts.length; i++) {
            if (field == Field.ANY && counts[i] == 0) continue;
            final int offset = closest != null && closest[i] >= 0 ? closest[i] : values.size() == 1 ? first[i] : -1;
            final TermEvidence measured = counts[i] == 0 ? TermEvidence.ABSENT : new TermEvidence(Match.PRESENT,
                    field == Field.ANY ? null : counts[i], offset < 0 ? List.of() : List.of(offset));
            evidence.computeIfAbsent(query.terms().get(i), word -> new EnumMap<>(Field.class)).put(field, measured);
        }
    }
}
