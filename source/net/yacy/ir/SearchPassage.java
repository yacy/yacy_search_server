// SPDX-License-Identifier: LGPL-2.1-or-later
package net.yacy.ir;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.yacy.document.SentenceReader;

/** A literal match in one sentence, with offsets in the original (display-case) text. */
record SearchPassage(String sentence, int first, int end, int terms, boolean quoted, boolean context) {
    static final int DISPLAY_LIMIT = 360;
    private static final int MATCH_LIMIT = DISPLAY_LIMIT - 4; // Reserve space for both ellipses.

    /** Compile once per retrieval. Parsed words contain only letters, numbers and combining marks. */
    static Pattern quotedPhrases(final SearchQuery query) {
        final StringJoiner choices = new StringJoiner("|");
        for (final var clause : query.clauses()) {
            if (clause.phrase() && clause.words().size() > 1 && clause.occurrence() != SearchQuery.Occurrence.EXCLUDED
                    && String.join(" ", clause.words()).length() <= MATCH_LIMIT) {
                choices.add(String.join("[^\\p{L}\\p{M}\\p{N}]++", clause.words()));
            }
        }
        return choices.length() == 0 ? null : Pattern.compile("(?<![\\p{L}\\p{M}\\p{N}])(?:" + choices + ")(?![\\p{L}\\p{M}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    static String prefix(final String text, final int limit) {
        if (text.length() <= limit) return text;
        return text.substring(0, Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit);
    }

    static SearchPassage find(final String text, final Set<String> positive, final Pattern quotedPhrases, final boolean peerExcerpt) {
        if (positive.isEmpty() || text.isEmpty()) return null;
        final String prefix = prefix(text, 32_768);
        final String[] fragments = peerExcerpt ? SearchCandidate.PASSAGE_BREAK.split(prefix) : new String[]{prefix};
        SearchPassage best = null;
        final var latest = new LinkedHashMap<String, Integer>(positive.size(), 0.75f, true);
        for (final String fragment : fragments) {
            final SentenceReader sentences = new SentenceReader(fragment);
            try {
                for (final StringBuilder line : sentences) {
                    latest.clear();
                    final String sentence = line.toString().strip();
                    final Matcher tokens = SearchQuery.WORD.matcher(sentence);
                    final Matcher phrases = quotedPhrases == null ? null : quotedPhrases.matcher(sentence);
                    boolean nextPhrase = phrases != null && phrases.find();
                    int phraseStart = -1;
                    while (tokens.find()) {
                        final String word = tokens.group().toLowerCase(Locale.ROOT);
                        if (!positive.contains(word)) continue;
                        while (nextPhrase && phrases.end() <= tokens.end()) {
                            phraseStart = phrases.start();
                            nextPhrase = phrases.find();
                        }
                        final boolean quoted = phraseStart >= 0 && tokens.end() - phraseStart <= MATCH_LIMIT;
                        latest.put(word, tokens.start());
                        // The oldest last occurrence is the start of the tightest window covering these words.
                        final var starts = latest.values().iterator();
                        while (starts.hasNext()) {
                            final int wordStart = starts.next();
                            final int start = quoted ? Math.min(wordStart, phraseStart) : wordStart;
                            final int width = tokens.end() - start;
                            if (width > MATCH_LIMIT) {
                                starts.remove();
                                continue;
                            }
                            // Prefer a sentence that explains the words over a heading containing only those words.
                            final boolean context = start > 0 || tokens.end() < sentence.length() - 1;
                            final SearchPassage candidate = new SearchPassage(sentence, start, tokens.end(), latest.size(), quoted, context);
                            if (candidate.betterThan(best)) {
                                best = candidate;
                                if (positive.size() == 1 && context && (phrases == null || quoted)) return best;
                            }
                            break;
                        }
                    }
                }
            } finally {
                sentences.close();
            }
        }
        return best;
    }

    boolean betterThan(final SearchPassage other) {
        if (other == null) return true;
        if (terms != other.terms) return terms > other.terms;
        if (quoted != other.quoted) return quoted;
        if (context != other.context) return context;
        return end - first < other.end - other.first;
    }

    /** Preserve a complete sentence if it fits. Otherwise clip around all the selected matches. */
    String excerpt(final int limit) {
        if (sentence.length() <= limit) return sentence;
        final int room = limit - 4;
        int left = Math.max(0, Math.min(sentence.length() - room, first - (room - (end - first)) / 2));
        int right = left + room;
        while (left > 0 && left < first && !Character.isWhitespace(sentence.charAt(left - 1))) left++;
        while (right < sentence.length() && right > end && !Character.isWhitespace(sentence.charAt(right))) right--;
        return (left > 0 ? "… " : "") + sentence.substring(left, right).strip() + (right < sentence.length() ? " …" : "");
    }
}
