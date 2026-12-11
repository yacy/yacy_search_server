/**
 *  DHTPeerResponse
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;

import net.yacy.cora.document.analysis.Classification;
import net.yacy.cora.document.encoding.ASCII;
import net.yacy.cora.document.encoding.UTF8;
import net.yacy.cora.document.id.DigestURL;
import net.yacy.cora.document.id.MultiProtocolURL;
import net.yacy.cora.order.Base64Order;
import net.yacy.cora.protocol.Domains;
import net.yacy.cora.util.ByteBuffer;
import net.yacy.crawler.retrieval.Response;
import net.yacy.ir.DHTRetrieval.Phase;
import net.yacy.ir.DHTRetrieval.Reply;
import net.yacy.ir.DHTRetrieval.Request;
import net.yacy.ir.SearchCandidate.TermEvidence;
import net.yacy.ir.SearchQuery.Field;
import net.yacy.ir.SearchQuery.Occurrence;
import net.yacy.kelondro.data.word.Word;
import net.yacy.kelondro.data.word.WordReferenceFactory;
import net.yacy.kelondro.data.word.WordReferenceRow;
import net.yacy.kelondro.util.FileUtils;
import net.yacy.kelondro.util.MapTools;
import net.yacy.utils.crypt;

/** Decode the existing search.html resource and indexabstract formats at the network boundary. */
public final class DHTPeerResponse {
    private static final Pattern ABSTRACT_GROUP = Pattern.compile("[A-Za-z0-9_-]{6}:[A-Za-z0-9_-]++");
    // Same tokenizer and lowercase filter as YaCy's text_general index analyzer.
    private static final StandardAnalyzer TEXT_ANALYZER = new StandardAnalyzer();

    private DHTPeerResponse() { }

    /** Protocol.Post has already buffered the body. Apply the classic peer-search size limit before parsing. */
    public static Map<String, String> parseTable(final byte[] body, final long deadline) throws IOException {
        if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) {
            throw new SocketTimeoutException("Peer search budget exhausted");
        }
        if (body == null || body.length == 0) throw new IOException("Missing peer search response");
        if (body.length > 200_000) throw new IOException("Peer search response exceeds 200000 bytes");
        return FileUtils.table(body);
    }

    public static Reply decode(final Request request, final Map<String, String> table, final int limit,
            final long deadline, final Predicate<DigestURL> accepted) throws IOException {
        final int count, matches;
        try {
            count = Integer.parseInt(table.get("count"));
            matches = Integer.parseInt(table.get("joincount"));
        } catch (final NumberFormatException e) {
            throw new IOException("Invalid DHT reply counts", e);
        }
        if (count < 0 || matches < 0) throw new IOException("Negative DHT reply counts");
        final SearchQuery query = request.branch.query();
        final Set<String> positiveTerms = Set.copyOf(query.positiveTerms());
        final Pattern quotedPhrases = SearchPassage.quotedPhrases(query);
        final List<SearchCandidate> candidates = new ArrayList<>();
        final Map<String, Set<String>> postings = new HashMap<>();
        final SearchCandidate.Source source = new SearchCandidate.Source(SearchCandidate.Backend.REMOTE_DHT, request.peer);
        // The endpoint can omit resourceN. Walk the actual rows so even a bogus count
        // cannot make us loop beyond the bounded response. Preserve the original ordinals.
        final int expected = request.phase == Phase.ABSTRACT ? 0 : Math.min(limit, count);
        final Map<Integer, String> rows = new TreeMap<>();
        for (final var entry : table.entrySet()) {
            final String key = entry.getKey();
            if (!key.startsWith("resource")) continue;
            try {
                final int i = Integer.parseInt(key, 8, key.length(), 10);
                if (i >= 0 && i < expected && key.equals("resource" + i)) rows.put(i, entry.getValue());
            } catch (final NumberFormatException ignored) {
                // Only numbered resource rows belong to the shortlist.
            }
        }
        int skipped = expected - rows.size();
        boolean truncated = request.phase != Phase.ABSTRACT && (count > limit || matches > count);
        boolean timedOut = false;
        final Set<String> seen = new HashSet<>();
        for (final var entry : rows.entrySet()) {
            if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) {
                timedOut = true;
                break;
            }
            try {
                final String row = entry.getValue();
                if (row == null || !row.startsWith("{") || !row.endsWith("}")) throw new IllegalArgumentException("Invalid resource");
                final Properties fields = MapTools.s2p(row.substring(1, row.length() - 1));
                final String hash = fields.getProperty("hash");
                final String urlText = decodeText(fields.getProperty("url"));
                if (urlText == null || fields.getProperty("wi") == null) throw new IllegalArgumentException("Missing URL or posting");
                final DigestURL url = new DigestURL(urlText);
                final WordReferenceRow ref = new WordReferenceRow(Base64Order.enhancedCoder.decodeString(fields.getProperty("wi")));
                if (!ASCII.String(url.hash()).equals(hash) || !Arrays.equals(url.hash(), ref.urlhash())
                        || (!request.urls.isEmpty() && !request.urls.contains(hash)) || seen.contains(hash) || !accepted.test(url)) {
                    skipped++;
                    continue;
                }
                final String language = fields.getProperty("lang");
                final String site = query.filters().site();
                if (site != null && !site.equalsIgnoreCase(url.getHost()) && !query.filters().siteAlias().equalsIgnoreCase(url.getHost())) {
                    skipped++;
                    continue;
                }
                if (query.filters().language() != null && !query.filters().language().equalsIgnoreCase(language)) {
                    skipped++;
                    continue;
                }
                final String normalUrl = url.toNormalform(true);
                final String filename = url.getFileName();
                final String rawExt = MultiProtocolURL.getFileExtension(filename);
                final int param = rawExt.indexOf(';');
                final String ext = param < 0 ? rawExt : rawExt.substring(0, param);
                if (query.filters().filetype() != null && !query.filters().filetype().equals(ext)) {
                    skipped++;
                    continue;
                }
                final String title = decodeText(fields.getProperty("descr"));
                if (query.filters().indexOnly() && (title == null || !title.toLowerCase(Locale.ROOT).startsWith("index of"))) {
                    skipped++;
                    continue;
                }
                // The native endpoint can return Solr's <b> highlights inside a raw snippet.
                // Remove those markers before checking adjacent words and render the result as text.
                final String peerText = displayText(fields, "snippet", Integer.MAX_VALUE)
                        .replace("<b>", "").replace("</b>", "").strip();
                final String excerpt = "null".equals(peerText) ? "" : peerText;
                if (!request.branch.metadataChecks().isEmpty()) {
                    final List<String> titleWords = title == null ? List.of() : indexedWords(title);
                    // Use the same URL components that Solr indexes. Never join host, path, filename and query.
                    final int dot = filename.lastIndexOf('.');
                    final String stem = dot < 0 ? filename : filename.substring(0, dot);
                    final List<String> urlKeywords = new ArrayList<>(Arrays.asList(url.getPaths()));
                    if (url.getHost() != null && url.getHost().contains(".")) urlKeywords.add(Domains.getSmartSLD(url.getHost()));
                    urlKeywords.add(stem);
                    urlKeywords.add(ext);
                    final List<String> filenameWords = indexedWords(MultiProtocolURL.toTokens(stem));
                    List<List<String>> passages = null;
                    boolean eligible = true;
                    for (final var clause : request.branch.metadataChecks()) {
                        final Field field = clause.field();
                        final List<String> words = clause.words();
                        boolean found = field != Field.URL && Collections.indexOfSubList(titleWords, words) >= 0;
                        if (!found && field != Field.TITLE) {
                            found = urlKeywords.contains(String.join(" ", words)) || Collections.indexOfSubList(filenameWords, words) >= 0;
                        }
                        if (!found && field == Field.ANY && !excerpt.isEmpty()) {
                            if (passages == null) {
                                passages = new ArrayList<>();
                                for (final String fragment : SearchCandidate.PASSAGE_BREAK.split(excerpt)) passages.add(indexedWords(fragment));
                            }
                            found = passages.stream().anyMatch(tokens -> Collections.indexOfSubList(tokens, words) >= 0);
                        }
                        if ((field == Field.TITLE && title == null) || found == (clause.occurrence() == Occurrence.EXCLUDED)) {
                            eligible = false;
                            break;
                        }
                    }
                    if (!eligible) {
                        skipped++;
                        continue;
                    }
                }

                final Map<String, EnumMap<Field, TermEvidence>> evidence = new HashMap<>();
                if (title != null) SearchCandidate.collectEvidence(query, Field.TITLE, List.of(title), evidence);
                SearchCandidate.collectEvidence(query, Field.URL, List.of(normalUrl), evidence);
                if (query.positiveTerms().size() > 1) {
                    if (!excerpt.isEmpty() && excerpt.length() <= SearchCandidate.MAX_FIELD_CHARS) {
                        SearchCandidate.collectEvidence(query, Field.ANY, Arrays.asList(SearchCandidate.PASSAGE_BREAK.split(excerpt)), evidence);
                    }
                    // A primary conjunction or the abstract intersection behind a secondary lookup
                    // establishes membership. Only a single-word posting supplies an individual TF.
                    for (final String word : request.branch.words()) {
                        evidence.computeIfAbsent(word, k -> new EnumMap<>(Field.class)).putIfAbsent(Field.ANY, TermEvidence.PRESENT);
                    }
                }
                final SearchCandidate.JoinedReference joined;
                if (request.words.size() == 1) {
                    joined = null;
                    final var fieldsForWord = evidence.computeIfAbsent(request.words.get(0), k -> new EnumMap<>(Field.class));
                    final var excerptMatch = fieldsForWord.getOrDefault(Field.ANY, TermEvidence.PRESENT);
                    fieldsForWord.put(Field.ANY, ref.hitcount() == 0 ? excerptMatch :
                            new TermEvidence(SearchCandidate.Match.PRESENT, ref.hitcount(), excerptMatch.positions()));
                } else {
                    joined = new SearchCandidate.JoinedReference(ref.hitcount(), ref.termFrequency(), ref.distance());
                }
                final Integer length = fields.containsKey("wc") ? Integer.valueOf(fields.getProperty("wc")) : null;
                final Instant modified = fields.containsKey("mod")
                        ? LocalDate.parse(fields.getProperty("mod"), DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay(ZoneOffset.UTC).toInstant() : null;
                String mime = displayText(fields, "mime", 160);
                if (mime.isEmpty()) {
                    final String dt = fields.getProperty("dt", "");
                    mime = dt.isEmpty() ? Classification.ext2mime(ext, "") : Response.doctype2mime(ext, dt.charAt(0))[0];
                }
                final SearchQuery.Domain domain = query.filters().domain();
                if (domain != SearchQuery.Domain.ALL) {
                    final String kind = Classification.getContentDomainFromMime(mime).name();
                    final boolean matchesDomain = domain == SearchQuery.Domain.TEXT ? !Set.of("IMAGE", "AUDIO", "VIDEO").contains(kind) : domain.name().equals(kind);
                    if (!matchesDomain && (query.filters().strict() || domain == SearchQuery.Domain.TEXT ||
                            Integer.parseInt(fields.getProperty("l" + domain.name().toLowerCase(Locale.ROOT), "0")) <= 0)) {
                        skipped++;
                        continue;
                    }
                }
                final Map<String, List<String>> facets = new HashMap<>();
                final String author = displayText(fields, "author", 512), tags = displayText(fields, "tags", 512);
                if (!author.isBlank()) facets.put("authors", List.of(author));
                if (!tags.isBlank()) facets.put("topics", Arrays.stream(tags.strip().split("[,;\\s]+", 25)).limit(24).toList());
                final String lat = fields.getProperty("lat", "0.0"), lon = fields.getProperty("lon", "0.0");
                Long bytes = null;
                if (fields.containsKey("size")) try { bytes = Long.valueOf(fields.getProperty("size")); }
                catch (final NumberFormatException ignored) { /* Optional peer metadata. */ }
                final SearchPassage match = SearchPassage.find(excerpt, positiveTerms, quotedPhrases, true);
                final String passage = SearchPassage.prefix(excerpt, 1000);
                final String snippet = SearchPassage.prefix(passage, SearchPassage.DISPLAY_LIMIT);
                final var display = new SearchCandidate.Display(snippet, mime, bytes,
                        lat.length() > 24 || lon.length() > 24 || ("0.0".equals(lat) && "0.0".equals(lon)) ? "" : lat + "," + lon,
                        facets, List.of(), passage.length() > snippet.length() ? passage : "",
                        match == null ? snippet : match.excerpt(SearchPassage.DISPLAY_LIMIT));
                final var document = new SearchCandidate.Document(hash, URI.create(normalUrl), title, language, length, modified, display);
                // URL admission can itself take time (for example, resolving an unfamiliar domain).
                if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) {
                    timedOut = true;
                    break;
                }
                candidates.add(new SearchCandidate(query, document, source, entry.getKey(), evidence, joined));
                seen.add(hash);
            } catch (final IOException | RuntimeException | AssertionError malformedRow) {
                // The native row and Base64 readers also use assertions for malformed wire input.
                skipped++;
            }
        }
        if (request.phase == Phase.ABSTRACT || (request.phase == Phase.PRIMARY && request.words.size() > 1)) {
            for (final String word : request.words) {
                if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) {
                    timedOut = true;
                    break;
                }
                final String encoded = table.get("indexabstract." + ASCII.String(Word.word2hash(word)));
                if (encoded == null || encoded.isEmpty()) continue;
                boolean valid = encoded.startsWith("{") && encoded.endsWith("}");
                // decompressIndex expects complete six-character host/path hash fragments.
                if (valid && encoded.length() > 2) for (final String group : encoded.substring(1, encoded.length() - 1).split(",", -1)) {
                    if ((group.length() - 7) % 6 != 0 || !ABSTRACT_GROUP.matcher(group).matches()) {
                        valid = false;
                        break;
                    }
                }
                if (!valid) {
                    if (request.phase == Phase.ABSTRACT) throw new IOException("Malformed index abstract");
                    truncated = true;
                    continue;
                }
                postings.put(word, WordReferenceFactory.decompressIndex(new ByteBuffer(encoded), request.peer).keySet());
            }
        }
        return new Reply(request, candidates, matches, skipped, truncated || timedOut, timedOut, postings);
    }

    private static List<String> indexedWords(final String text) throws IOException {
        final List<String> words = new ArrayList<>();
        try (final var stream = TEXT_ANALYZER.tokenStream("", text)) {
            final var term = stream.addAttribute(CharTermAttribute.class);
            final var position = stream.addAttribute(PositionIncrementAttribute.class);
            stream.reset();
            while (stream.incrementToken()) {
                if (position.getPositionIncrement() > 1) words.add(""); // A skipped token breaks adjacency.
                words.add(term.toString());
            }
            stream.end();
        }
        return words;
    }

    private static String displayText(final Properties fields, final String name, final int limit) {
        try {
            final String value = decodeText(fields.getProperty(name));
            return value == null ? "" : value.substring(0, Math.min(limit, value.length()));
        } catch (final IOException | IllegalArgumentException malformed) {
            return "";
        }
    }

    /** Older peers may gzip an individual metadata value inside the size-limited response. */
    private static String decodeText(final String encoded) throws IOException {
        if (encoded == null) return null;
        if (encoded.equals("b|") || encoded.equals("p|")) return "";
        if (!encoded.startsWith("z|")) return crypt.simpleDecode(encoded);
        try (final var gzip = new GZIPInputStream(new ByteArrayInputStream(Base64Order.enhancedCoder.decode(encoded.substring(2))))) {
            final byte[] value = gzip.readNBytes(SearchCandidate.MAX_FIELD_CHARS + 1);
            if (value.length > SearchCandidate.MAX_FIELD_CHARS) throw new IOException("Oversized compressed metadata");
            return UTF8.String(value);
        }
    }
}
