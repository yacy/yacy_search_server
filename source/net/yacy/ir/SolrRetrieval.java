/**
 *  SolrRetrieval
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
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.apache.lucene.index.IndexableField;
import org.apache.lucene.search.TotalHits;
import org.apache.solr.client.solrj.SolrQuery;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrException;
import org.apache.solr.core.SolrCore;
import org.apache.solr.request.SolrQueryRequest;
import org.apache.solr.request.SolrRequestInfo;
import org.apache.solr.response.ResultContext;
import org.apache.solr.response.SolrQueryResponse;
import org.apache.solr.search.DocIterator;
import org.apache.solr.search.DocList;

import net.yacy.cora.federate.solr.connector.EmbeddedSolrConnector;
import net.yacy.ir.SearchCandidate.Document;
import net.yacy.ir.SearchCandidate.Match;
import net.yacy.ir.SearchCandidate.TermEvidence;
import net.yacy.ir.SearchQuery.Clause;
import net.yacy.ir.SearchQuery.Field;
import net.yacy.ir.SearchQuery.Domain;
import net.yacy.cora.document.analysis.Classification;
import net.yacy.cora.document.id.MultiProtocolURL;
import net.yacy.kelondro.data.meta.URIMetadataNode;
import net.yacy.search.schema.CollectionConfiguration;
import net.yacy.search.schema.CollectionSchema;

/** Local collection retrieval. Each call owns its Solr request and reads one searcher snapshot. */
public final class SolrRetrieval implements SearchExecution.PagedLocalIndex {
    private final EmbeddedSolrConnector connector;
    private final Map<String, String> facetFields;

    public SolrRetrieval(final EmbeddedSolrConnector connector) {
        this(connector, null);
    }

    /** Enable bounded display metadata. Additional stored facet fields map to their navigator names. */
    public SolrRetrieval(final EmbeddedSolrConnector connector, final Map<String, String> extraFacets) {
        this.connector = Objects.requireNonNull(connector);
        if (extraFacets == null) this.facetFields = null;
        else {
            final Map<String, String> fields = new HashMap<>(Map.of(CollectionSchema.author_sxt.getSolrFieldName(), "authors",
                    CollectionSchema.keywords.getSolrFieldName(), "topics", CollectionSchema.collection_sxt.getSolrFieldName(), "collections",
                    CollectionSchema.dates_in_content_dts.getSolrFieldName(), "dates"));
            fields.putAll(extraFacets);
            this.facetFields = Map.copyOf(fields);
        }
    }

    /**
     * Local hit count before the row limit and invalid-row skips. A time-limited Solr count is
     * inexact. If only the subsequent evidence scan times out, the count can still be exact.
     */
    public record Result(List<SearchCandidate> candidates, long totalMatches, boolean exactTotal,
            boolean partial, int skippedRows) {
        public Result {
            candidates = List.copyOf(candidates);
        }
    }

    /**
     * Fetches the first {@code limit} rows by Solr relevance, with URL hash as a stable tie break.
     * The budget is in milliseconds. Solr can return partial matches and the field scan checks
     * the remaining budget between rows. Zero rows requests the count only.
     * Only indexed pages with HTTP status 200 participate, as in YaCy collection searches.
     * Site filters include the www alias. URL clauses search indexed host, path and filename
     * components. Phrase matches must occur within one indexed field value.
     */
    @Override
    public Result search(final SearchQuery query, final int limit, final int timeAllowedMillis) throws IOException {
        return search(query, 0, limit, timeAllowedMillis);
    }

    @Override
    public Result search(final SearchQuery query, final int offset, final int limit, final int timeAllowedMillis) throws IOException {
        return search(query, offset, limit, timeAllowedMillis, Set.of());
    }

    @Override
    public Result matchHashes(final SearchQuery query, final Set<String> hashes, final int timeAllowedMillis) throws IOException {
        if (hashes.isEmpty()) return new Result(List.of(), 0, true, false, 0);
        return search(query, 0, hashes.size(), timeAllowedMillis, hashes);
    }

    private Result search(final SearchQuery query, final int offset, final int limit, final int timeAllowedMillis,
            final Set<String> hashes) throws IOException {
        Objects.requireNonNull(query);
        if (offset < 0 || limit < 0 || timeAllowedMillis < 1) throw new IllegalArgumentException("Invalid row offset, limit or time budget");
        if (this.connector.getServer() == null || this.connector.isClosed()) throw new IOException("Local Solr is closed");
        if (query.clauses().isEmpty() && query.filters().equals(SearchQuery.Filters.NONE)) {
            return new Result(List.of(), 0, true, false, 0);
        }
        final long start = System.nanoTime();
        final long budget = TimeUnit.MILLISECONDS.toNanos(timeAllowedMillis);
        final Select select = select(query, offset, limit, hashes);
        final var params = select.params();
        final Set<String> stored = select.fields();
        final long remaining = budget - (System.nanoTime() - start);
        if (remaining <= 0) return new Result(List.of(), 0, false, true, 0);
        params.setTimeAllowed((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
        final List<SearchCandidate> candidates = new ArrayList<>();
        final var decoder = new RowDecoder(query, SearchCandidate.Source.LOCAL_SOLR);
        int skipped = 0;
        try (final SolrQueryRequest request = this.connector.request(params)) {
            final SolrCore core = request.getCore();
            final SolrQueryResponse response = new SolrQueryResponse();
            // Solr's query limits use the active request context. Release it on every exit.
            SolrRequestInfo.setRequestInfo(new SolrRequestInfo(request, response));
            try {
                core.execute(core.getRequestHandler(EmbeddedSolrConnector.SELECT), request, response);
                if (response.getException() != null) throw new IOException("Local Solr select failed", response.getException());
                boolean partial = !SolrQueryResponse.haveCompleteResults(response.getResponseHeader());
                if (!(response.getResponse() instanceof final ResultContext context)) {
                    if (partial) return new Result(List.of(), 0, false, true, 0);
                    throw new IOException("Local Solr select returned no document list");
                }
                final DocList matches = context.getDocList();
                final boolean exact = !partial && matches.hitCountRelation() == TotalHits.Relation.EQUAL_TO;
                final DocIterator rows = matches.iterator();
                for (int ordinal = offset; rows.hasNext(); ordinal++) {
                    if (System.nanoTime() - start >= budget) {
                        partial = true;
                        break;
                    }
                    // A cache hit can include lazy fields outside fl. Only convert the requested fields.
                    final var indexed = request.getSearcher().getDocFetcher().doc(rows.nextDoc(), stored);
                    final var projected = new org.apache.lucene.document.Document();
                    for (final IndexableField field : indexed) {
                        if (stored.contains(field.name())) projected.add(field);
                    }
                    final SolrDocument row = this.connector.doc2SolrDoc(projected);
                    final SearchCandidate candidate = decoder.decode(row, ordinal);
                    if (candidate == null) skipped++;
                    else candidates.add(candidate);
                }
                return new Result(candidates, matches.matches(), exact && !query.filters().indexOnly(), partial, skipped);
            } finally {
                SolrRequestInfo.clearRequestInfo();
            }
        } catch (final SolrException e) {
            throw new IOException("Local Solr select failed", e);
        }
    }

    record Select(SolrQuery params, Set<String> fields) { }

    Select select(final SearchQuery query, final int offset, final int limit, final Set<String> hashes) {
        final String id = CollectionSchema.id.getSolrFieldName();
        final String sku = CollectionSchema.sku.getSolrFieldName();
        final String title = CollectionSchema.title.getSolrFieldName();
        final String body = CollectionSchema.text_t.getSolrFieldName();
        final String language = CollectionSchema.language_s.getSolrFieldName();
        final String length = CollectionSchema.wordcount_i.getSolrFieldName();
        final String modified = CollectionSchema.last_modified.getSolrFieldName();
        final List<String> urlKeywords = List.of(CollectionSchema.host_organization_s.getSolrFieldName(),
                CollectionSchema.url_paths_sxt.getSolrFieldName(), CollectionSchema.url_file_name_s.getSolrFieldName(),
                CollectionSchema.url_file_ext_s.getSolrFieldName());

        final StringJoiner expression = new StringJoiner(" ");
        if (query.positiveTerms().isEmpty()) expression.add("+*:*"); // Anchor exclusion-only and filter-only searches.
        for (final Clause clause : query.clauses()) {
            // Clause words are normalized letters, marks and numbers. Quoting also protects words like AND.
            final String quoted = "\"" + String.join(" ", clause.words()) + "\"";
            final StringJoiner fields = new StringJoiner(" OR ", "(", ")");
            final List<String> textFields = new ArrayList<>(4);
            if (clause.field() == Field.TITLE || clause.field() == Field.ANY) textFields.add(title);
            if (clause.field() == Field.BODY || clause.field() == Field.ANY) textFields.add(body);
            if (clause.field() == Field.ANY && query.filters().domain() == Domain.IMAGE) textFields.add(CollectionSchema.images_text_t.getSolrFieldName());
            if (clause.field() == Field.URL || clause.field() == Field.ANY) {
                textFields.add(CollectionSchema.url_file_name_tokens_t.getSolrFieldName());
                for (final String field : urlKeywords) fields.add(field + ":" + quoted);
            }
            if (clause.phrase() || clause.occurrence() == SearchQuery.Occurrence.EXCLUDED) {
                // Surround's W requires consecutive indexed terms in one field, without query-time synonyms.
                final String literal = clause.words().size() == 1 ? quoted : "W(\"" + String.join("\",\"", clause.words()) + "\")";
                fields.add("{!surround v='" + String.join(":", textFields) + ":" + literal + "'}");
            } else {
                for (final String field : textFields) fields.add(field + ":" + quoted);
            }
            final String sign = switch (clause.occurrence()) {
                case REQUIRED -> "+";
                case OPTIONAL -> "";
                case EXCLUDED -> "-";
            };
            expression.add(sign + fields);
        }
        final SolrQuery params = new SolrQuery(expression.toString());
        params.set("defType", "lucene");
        params.set("q.op", "OR");
        params.set("distrib", false);
        params.setStart(offset).setRows(limit);
        params.setSort("score", SolrQuery.ORDER.desc).addSort(id, SolrQuery.ORDER.asc);
        params.addFilterQuery(CollectionSchema.httpstatus_i.getSolrFieldName() + ":200");
        if (query.filters().site() != null) {
            final String host = query.filters().site();
            params.addFilterQuery(CollectionSchema.host_s.getSolrFieldName() + ":(\"" + host + "\" OR \"" + query.filters().siteAlias() + "\")");
        }
        if (query.filters().language() != null) {
            // language_s is a case-sensitive keyword. BCP 47 tags can arrive in mixed case in imported indexes.
            final String tag = query.filters().language();
            final StringBuilder pattern = new StringBuilder(language).append(":/");
            for (int i = 0; i < tag.length(); i++) {
                final char c = tag.charAt(i);
                if (Character.isLetter(c)) pattern.append('[').append(Character.toLowerCase(c)).append(Character.toUpperCase(c)).append(']');
                else pattern.append(c); // A validated language tag contains only ASCII letters, digits and hyphens.
            }
            params.addFilterQuery(pattern.append('/').toString());
        }
        if (query.filters().filetype() != null) params.addFilterQuery(CollectionSchema.url_file_ext_s.getSolrFieldName() + ":\"" + query.filters().filetype() + "\"");
        if (query.filters().indexOnly()) params.addFilterQuery(title + ":\"index of\"");
        if (query.filters().collection() != null) {
            params.set("irCollection", query.filters().collection());
            params.addFilterQuery("{!term f=" + CollectionSchema.collection_sxt.getSolrFieldName() + " v=$irCollection}");
        }

        final Domain domain = query.filters().domain();
        if (!hashes.isEmpty()) {
            params.set("irHashes", String.join(",", hashes));
            params.addFilterQuery("{!terms f=" + id + " v=$irHashes cache=false}");
        }
        final String mime = CollectionSchema.content_type.getSolrFieldName();
        final CollectionSchema links = switch (domain) {
            case IMAGE -> CollectionSchema.images_urlstub_sxt;
            case AUDIO -> CollectionSchema.audiolinkscount_i;
            case VIDEO -> CollectionSchema.videolinkscount_i;
            case APP -> CollectionSchema.applinkscount_i;
            default -> null;
        };
        if (links != null) {
            String fq = mime + ":(" + (domain == Domain.APP ? "application" : domain.name().toLowerCase(Locale.ROOT)) + "/*)";
            if (!query.filters().strict()) fq += " OR " + links.getSolrFieldName() + (domain == Domain.IMAGE ? ":[* TO *]" : ":[1 TO *]");
            params.addFilterQuery(fq);
        } else if (domain == Domain.TEXT) params.addFilterQuery("-" + mime + ":(image/* OR audio/* OR video/*)");
        final Set<String> stored = new HashSet<>(Set.of(id, sku, title, language, length, modified));
        if (!query.terms().isEmpty() || this.facetFields != null) stored.add(body);
        if (this.facetFields != null) {
            stored.addAll(this.facetFields.keySet());
            for (final CollectionSchema field : List.of(CollectionSchema.content_type, CollectionSchema.size_i,
                    CollectionSchema.description_txt, CollectionSchema.coordinate_p)) stored.add(field.getSolrFieldName());
            if (links != null && !query.filters().strict()) {
                final List<CollectionSchema> mediaFields = domain == Domain.IMAGE
                        ? List.of(CollectionSchema.images_protocol_sxt, CollectionSchema.images_urlstub_sxt)
                        : List.of(CollectionSchema.inboundlinks_protocol_sxt, CollectionSchema.inboundlinks_urlstub_sxt,
                                CollectionSchema.outboundlinks_protocol_sxt, CollectionSchema.outboundlinks_urlstub_sxt);
                for (final CollectionSchema field : mediaFields) stored.add(field.getSolrFieldName());
            }
        }
        params.setFields(stored.toArray(String[]::new));
        return new Select(params, stored);
    }

    /** Local and peer Solr rows use the same display and ranking evidence. */
    final class RowDecoder {
        private final SearchQuery query;
        private final SearchCandidate.Source source;
        private final Set<String> positiveTerms, requiredWords;
        private final Pattern quotedPhrases;

        RowDecoder(final SearchQuery query, final SearchCandidate.Source source) {
            this.query = query;
            this.source = source;
            this.positiveTerms = Set.copyOf(query.positiveTerms());
            this.quotedPhrases = SolrRetrieval.this.facetFields == null ? null : SearchPassage.quotedPhrases(query);
            this.requiredWords = new HashSet<>();
            if (positiveTerms.size() > 1) for (final Clause clause : query.clauses()) {
                if (clause.field() == Field.ANY && clause.occurrence() == SearchQuery.Occurrence.REQUIRED) requiredWords.addAll(clause.words());
            }
        }

        SearchCandidate decode(final SolrDocument row, final int ordinal) {
            final String hash = (String) row.getFirstValue(CollectionSchema.id.getSolrFieldName());
            if (hash == null) return null;
            final String url = (String) row.getFirstValue(CollectionSchema.sku.getSolrFieldName());
            final String title = CollectionSchema.title.getSolrFieldName();
            final String firstTitle = (String) row.getFirstValue(title);
            if (query.filters().indexOnly() && (firstTitle == null || !firstTitle.toLowerCase(Locale.ROOT).startsWith("index of"))) return null;
            final Date date = (Date) row.getFirstValue(CollectionSchema.last_modified.getSolrFieldName());
            final Instant timestamp = date == null ? null : date.toInstant();
            final Document document;
            try {
                document = new Document(hash, url == null ? null : URI.create(url),
                        firstTitle != null && firstTitle.length() > SearchCandidate.MAX_FIELD_CHARS ? null : firstTitle,
                        (String) row.getFirstValue(CollectionSchema.language_s.getSolrFieldName()),
                        (Integer) row.getFirstValue(CollectionSchema.wordcount_i.getSolrFieldName()), timestamp,
                        facetFields == null ? SearchCandidate.Display.EMPTY : display(row, query, positiveTerms, quotedPhrases));
            } catch (final IllegalArgumentException invalidDocument) {
                return null;
            }
            final Map<String, EnumMap<Field, TermEvidence>> evidence = new HashMap<>();
            SearchCandidate.collectEvidence(query, Field.TITLE, row.getFieldValues(title), evidence);
            SearchCandidate.collectEvidence(query, Field.BODY, row.getFieldValues(CollectionSchema.text_t.getSolrFieldName()), evidence);
            SearchCandidate.collectEvidence(query, Field.URL, row.getFieldValues(CollectionSchema.sku.getSolrFieldName()), evidence);
            for (final String word : requiredWords) {
                // Solr verified the required clause even if the matching field is unavailable
                // to the evidence scan (for example an oversized body or indexed image text).
                evidence.computeIfAbsent(word, k -> new EnumMap<>(Field.class)).put(Field.ANY, TermEvidence.PRESENT);
            }
            return new SearchCandidate(query, document, source, ordinal, evidence, null);
        }
    }

    private SearchCandidate.Display display(final SolrDocument row, final SearchQuery query, final Set<String> positiveTerms, final Pattern quotedPhrases) {
        final Map<String, List<String>> facets = new HashMap<>();
        for (final var field : this.facetFields.entrySet()) {
            final var values = row.getFieldValues(field.getKey());
            if (values == null) continue;
            final Set<String> labels = new LinkedHashSet<>();
            for (final Object value : values) {
                if (value == null) continue;
                final String text = value instanceof Date d ? d.toInstant().toString().substring(0, 10) : value.toString();
                final String bounded = text.substring(0, Math.min(512, text.length()));
                for (final String label : field.getValue().equals("topics") ? bounded.split("[,;\\s]+") : new String[]{bounded}) {
                    if (!label.isBlank()) labels.add(label.strip());
                    if (labels.size() == 24) break;
                }
                if (labels.size() == 24) break;
            }
            if (!labels.isEmpty()) facets.put(field.getValue(), List.copyOf(labels));
        }
        final String body = Objects.toString(row.getFirstValue(CollectionSchema.text_t.getSolrFieldName()), "");
        final String descriptionField = CollectionSchema.description_txt.getSolrFieldName();
        final String description = Objects.toString(row.getFirstValue(descriptionField), "");
        final SearchPassage bodyMatch = SearchPassage.find(body, positiveTerms, quotedPhrases, false);
        SearchPassage best = bodyMatch;
        final var descriptions = row.getFieldValues(descriptionField);
        if (descriptions != null && !positiveTerms.isEmpty()) {
            // Description fields can contain several independent text values.
            for (final Object value : descriptions) {
                if (best != null && best.context() && best.terms() == positiveTerms.size() && (quotedPhrases == null || best.quoted())) break;
                final SearchPassage match = SearchPassage.find(Objects.toString(value, ""), positiveTerms, quotedPhrases, false);
                if (match != null && match.betterThan(best)) best = match;
            }
        }
        final String summary = SearchPassage.prefix(description, SearchPassage.DISPLAY_LIMIT).strip();
        final String resultPassage = best != null ? best.excerpt(SearchPassage.DISPLAY_LIMIT) :
                summary.isEmpty() ? SearchPassage.prefix(body, SearchPassage.DISPLAY_LIMIT).strip() : summary;
        final String passage = body.length() <= 640 || bodyMatch == null ? SearchPassage.prefix(body, 640).strip() : bodyMatch.excerpt(640);
        final Set<String> media = new LinkedHashSet<>();
        final Domain domain = query.filters().domain();
        if (domain == Domain.IMAGE) {
            final var stubs = row.getFieldValues(CollectionSchema.images_urlstub_sxt.getSolrFieldName());
            if (stubs != null) {
                final var protocols = CollectionConfiguration.indexedList2protocolList(
                        row.getFieldValues(CollectionSchema.images_protocol_sxt.getSolrFieldName()), stubs.size());
                int i = 0;
                for (final Object stub : stubs) {
                    if (stub instanceof String s && s.length() <= 2048) media.add(protocols.get(i) + "://" + s);
                    if (++i >= 16) break;
                }
            }
        } else if (domain == Domain.AUDIO || domain == Domain.VIDEO || domain == Domain.APP) {
            for (final boolean inbound : List.of(true, false)) {
                final var urls = URIMetadataNode.getLinks(row, inbound);
                while (urls.hasNext() && media.size() < 16) {
                    final String url = urls.next();
                    if (url.length() > 2048) continue;
                    final String path = url.split("[?#]", 2)[0];
                    if (Classification.getContentDomainFromExt(MultiProtocolURL.getFileExtension(path)).name().equals(domain.name())) media.add(url);
                }
            }
        }
        final Object bytes = row.getFirstValue(CollectionSchema.size_i.getSolrFieldName());
        return new SearchCandidate.Display(summary.isEmpty() ? resultPassage : summary,
                Objects.toString(row.getFirstValue(CollectionSchema.content_type.getSolrFieldName()), ""),
                bytes instanceof Number n ? n.longValue() : null, Objects.toString(row.getFirstValue(CollectionSchema.coordinate_p.getSolrFieldName()), ""),
                facets, List.copyOf(media), passage, resultPassage);
    }
}
