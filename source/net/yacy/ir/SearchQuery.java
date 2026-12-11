/**
 *  SearchQuery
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

import java.net.IDN;
import java.util.ArrayList;
import java.util.IllformedLocaleException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable input shared by retrieval and ranking. A word has one zero-based
 * ordinal for the lifetime of the query, including when used in several fields
 * or clauses. Adapters can bind these words to Solr queries or YaCy wire hashes.
 * All required clauses must match and excluded clauses veto the document.
 * If there are positive clauses but none is required, at least one optional
 * clause must match. A phrase matches adjacent words in order within one field.
 */
public final class SearchQuery {
    public enum Occurrence { REQUIRED, OPTIONAL, EXCLUDED }
    public enum Field { ANY, TITLE, BODY, URL }
    public enum Domain { ALL, TEXT, IMAGE, AUDIO, VIDEO, APP }

    // Same word boundaries and lowercase convention as ir/mediawiki/markdown_to_term_frequency.py.
    static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}]*");
    private static final Pattern ITEM = Pattern.compile("\\s+|(?<sign>[+?-]?+)"
            + "(?:(?<field>[a-zA-Z][a-zA-Z0-9_-]*):)?+"
            + "(?:\"(?<phrase>[^\"]*)\"|(?<word>[^\\s\"]+))(?=\\s|\\z)", Pattern.UNICODE_CHARACTER_CLASS);

    /** A single word or an ordered, adjacent phrase. Exclusion applies to the entire clause. */
    public record Clause(Occurrence occurrence, Field field, List<String> words, boolean phrase) {
        public Clause(final Occurrence occurrence, final Field field, final List<String> words) {
            this(occurrence, field, words, words.size() > 1);
        }

        public Clause {
            Objects.requireNonNull(occurrence);
            Objects.requireNonNull(field);
            words = List.copyOf(words);
            if (words.isEmpty()) throw new IllegalArgumentException("Empty clause");
            if (!phrase && words.size() > 1) throw new IllegalArgumentException("Multiple words require a phrase");
            for (final String word : words) {
                if (!WORD.matcher(word).matches() || !word.equals(word.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("Expected a normalized word: " + word);
                }
            }
        }
    }

    /** A null site, language, collection or filename extension leaves that attribute unrestricted. */
    public record Filters(String site, String language, Domain domain, boolean strict, String collection,
            boolean indexOnly, String filetype) {
        public static final Filters NONE = new Filters(null, null);

        public Filters(final String site, final String language, final Domain domain, final boolean strict,
                final String collection, final boolean indexOnly) {
            this(site, language, domain, strict, collection, indexOnly, null);
        }

        public Filters(final String site, final String language, final Domain domain, final boolean strict, final String collection) {
            this(site, language, domain, strict, collection, false);
        }

        public Filters(final String site, final String language, final Domain domain, final boolean strict) {
            this(site, language, domain, strict, null);
        }

        public Filters(final String site, final String language) {
            this(site, language, Domain.ALL, false);
        }

        public Filters {
            Objects.requireNonNull(domain);
            if (site != null) {
                site = IDN.toASCII(site, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
                if (site.endsWith(".")) site = site.substring(0, site.length() - 1);
                if (site.isEmpty()) throw new IllegalArgumentException("Empty site host");
            }
            if (language != null) {
                if (language.isBlank()) throw new IllegalArgumentException("Empty language tag");
                try {
                    language = new Locale.Builder().setLanguageTag(language).build().toLanguageTag();
                } catch (final IllformedLocaleException e) {
                    throw new IllegalArgumentException("Invalid language tag: " + language, e);
                }
            }
            if (filetype != null) {
                if (filetype.startsWith(".")) filetype = filetype.substring(1);
                if (!filetype.matches("[a-zA-Z0-9]+")) throw new IllegalArgumentException("Expected a filename extension after filetype:");
                filetype = filetype.toLowerCase(Locale.ROOT);
            }
        }

        /** The other spelling included by YaCy's site restriction. Only meaningful with a site filter. */
        String siteAlias() {
            return site.startsWith("www.") ? site.substring(4) : "www." + site;
        }
    }

    private final String originalText;
    private final List<Clause> clauses;
    private final Filters filters;
    private final List<String> terms;
    private final List<String> positiveTerms;
    private final Map<String, Integer> ordinals;

    /** Builds a structured query directly. The clauses and filters are authoritative. */
    public SearchQuery(final String originalText, final List<Clause> clauses, final Filters filters) {
        this.originalText = Objects.requireNonNull(originalText);
        this.clauses = List.copyOf(clauses);
        this.filters = Objects.requireNonNull(filters);
        final Map<String, Integer> byWord = new LinkedHashMap<>();
        final LinkedHashSet<String> positive = new LinkedHashSet<>();
        for (final Clause clause : this.clauses) {
            for (final String word : clause.words()) {
                byWord.putIfAbsent(word, byWord.size());
                if (clause.occurrence() != Occurrence.EXCLUDED) positive.add(word);
            }
        }
        this.terms = List.copyOf(byWord.keySet());
        this.positiveTerms = List.copyOf(positive);
        this.ordinals = Map.copyOf(byWord);
    }

    /**
     * Parses plain words (required by default), quoted phrases, +required,
     * ?optional and -excluded clauses. A title:, body: or url: prefix scopes a
     * word or phrase. site:host, /language/tag and filetype:ext are explicit filters.
     * Unsupported field names and malformed clauses are rejected. This small
     * grammar is independent of the backend query languages.
     */
    public static SearchQuery parse(final String text) {
        final Matcher item = ITEM.matcher(text);
        final List<Clause> clauses = new ArrayList<>();
        String site = null;
        String language = null;
        String filetype = null;
        int offset = 0;
        while (offset < text.length()) {
            item.region(offset, text.length());
            if (!item.lookingAt()) throw new IllegalArgumentException("Invalid query at offset " + offset);
            offset = item.end();
            final String sign = item.group("sign");
            if (sign == null) continue; // whitespace
            final Occurrence occurrence = switch (sign) {
                case "-" -> Occurrence.EXCLUDED;
                case "?" -> Occurrence.OPTIONAL;
                default -> Occurrence.REQUIRED;
            };
            final String fieldName = item.group("field");
            final String phrase = item.group("phrase");
            final String word = item.group("word");
            if ("site".equalsIgnoreCase(fieldName)) {
                if (site != null || !sign.isEmpty() || word == null) throw new IllegalArgumentException("Invalid site filter");
                site = word;
                continue;
            }
            if ("filetype".equalsIgnoreCase(fieldName)) {
                if (filetype != null || !sign.isEmpty() || word == null) throw new IllegalArgumentException("Invalid filetype filter");
                filetype = word;
                continue;
            }
            if (fieldName == null && word != null && word.regionMatches(true, 0, "/language/", 0, "/language/".length())) {
                if (language != null || !sign.isEmpty()) throw new IllegalArgumentException("Invalid language filter");
                language = word.substring("/language/".length());
                continue;
            }
            final Field field = fieldName == null ? Field.ANY : switch (fieldName.toLowerCase(Locale.ROOT)) {
                case "title" -> Field.TITLE;
                case "body" -> Field.BODY;
                case "url" -> Field.URL;
                default -> throw new IllegalArgumentException("Unknown query field: " + fieldName);
            };
            final List<String> words = tokenize(phrase == null ? word : phrase);
            if (words.isEmpty()) throw new IllegalArgumentException("Expected a word at offset " + item.start());
            if (phrase != null) {
                clauses.add(new Clause(occurrence, field, words, true));
            } else {
                for (final String token : words) clauses.add(new Clause(occurrence, field, List.of(token)));
            }
        }
        return new SearchQuery(text, clauses, new Filters(site, language, Domain.ALL, false, null, false, filetype));
    }

    /** Yields lowercase dictionary keys in order, retaining accents and repeated words. */
    public static List<String> tokenize(final String text) {
        final Matcher matcher = wordMatcher(text);
        final List<String> words = new ArrayList<>();
        while (matcher.find()) words.add(matcher.group());
        return List.copyOf(words);
    }

    // Retrieval can scan a stored field without allocating a list of all its words.
    static Matcher wordMatcher(final String text) {
        return WORD.matcher(text.toLowerCase(Locale.ROOT));
    }

    public String originalText() { return this.originalText; }
    public List<Clause> clauses() { return this.clauses; }
    public Filters filters() { return this.filters; }

    /** All distinct words in first-appearance order, including words needed to check exclusions. */
    public List<String> terms() { return this.terms; }

    /** Distinct ranking terms in order of first positive use. An exclusion alone contributes no weight. */
    public List<String> positiveTerms() { return this.positiveTerms; }

    public int termOrdinal(final String word) {
        final int ordinal = findTermOrdinal(word);
        if (ordinal < 0) throw new IllegalArgumentException("Word outside query: " + word);
        return ordinal;
    }

    int findTermOrdinal(final String word) {
        return this.ordinals.getOrDefault(word, -1);
    }
}
