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
import net.yacy.document.SentenceReader;
import net.yacy.document.SnippetExtractor;
import net.yacy.kelondro.data.meta.URIMetadataNode;
import net.yacy.search.schema.CollectionConfiguration;
import net.yacy.search.schema.CollectionSchema;

/** Local collection retrieval. Each call owns its Solr request and reads one searcher snapshot. */
public final class SolrRetrieval implements SearchExecution.LocalIndex {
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
        return search(query, limit, timeAllowedMillis, Set.of());
    }

    @Override
    public Result matchHashes(final SearchQuery query, final Set<String> hashes, final int timeAllowedMillis) throws IOException {
        if (hashes.isEmpty()) return new Result(List.of(), 0, true, false, 0);
        return search(query, hashes.size(), timeAllowedMillis, hashes);
    }

    private Result search(final SearchQuery query, final int limit, final int timeAllowedMillis,
            final Set<String> hashes) throws IOException {
        Objects.requireNonNull(query);
        if (limit < 0 || timeAllowedMillis < 1) throw new IllegalArgumentException("Invalid row limit or time budget");
        if (this.connector.getServer() == null || this.connector.isClosed()) throw new IOException("Local Solr is closed");
        if (query.clauses().isEmpty() && query.filters().equals(SearchQuery.Filters.NONE)) {
            return new Result(List.of(), 0, true, false, 0);
        }
        final long start = System.nanoTime();
        final long budget = TimeUnit.MILLISECONDS.toNanos(timeAllowedMillis);
        final String id = CollectionSchema.id.getSolrFieldName();
        final String sku = CollectionSchema.sku.getSolrFieldName();
        final String title = CollectionSchema.title.getSolrFieldName();
        final String body = CollectionSchema.text_t.getSolrFieldName();
        final String language = CollectionSchema.language_s.getSolrFieldName();
        final String length = CollectionSchema.wordcount_i.getSolrFieldName();
        final String modified = CollectionSchema.last_modified.getSolrFieldName();
        final List<String> urlFields = List.of(CollectionSchema.host_organization_s.getSolrFieldName(),
                CollectionSchema.url_paths_sxt.getSolrFieldName(), CollectionSchema.url_file_name_s.getSolrFieldName(),
                CollectionSchema.url_file_name_tokens_t.getSolrFieldName(), CollectionSchema.url_file_ext_s.getSolrFieldName());

        final StringJoiner expression = new StringJoiner(" ");
        if (query.positiveTerms().isEmpty()) expression.add("+*:*"); // Anchor exclusion-only and filter-only searches.
        for (final Clause clause : query.clauses()) {
            // Clause words are normalized letters, marks and numbers. Quoting also protects words like AND.
            final String phrase = ":\"" + String.join(" ", clause.words()) + "\"";
            final StringJoiner fields = new StringJoiner(" OR ", "(", ")");
            if (clause.field() == Field.TITLE || clause.field() == Field.ANY) fields.add(title + phrase);
            if (clause.field() == Field.BODY || clause.field() == Field.ANY) fields.add(body + phrase);
            if (clause.field() == Field.ANY && query.filters().domain() == Domain.IMAGE) fields.add(CollectionSchema.images_text_t.getSolrFieldName() + phrase);
            if (clause.field() == Field.URL || clause.field() == Field.ANY) {
                for (final String field : urlFields) fields.add(field + phrase);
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
        params.setStart(0).setRows(limit);
        params.setSort("score", SolrQuery.ORDER.desc).addSort(id, SolrQuery.ORDER.asc);
        params.addFilterQuery(CollectionSchema.httpstatus_i.getSolrFieldName() + ":200");
        if (query.filters().site() != null) {
            final String host = query.filters().site();
            final String alias = host.startsWith("www.") ? host.substring(4) : "www." + host;
            params.addFilterQuery(CollectionSchema.host_s.getSolrFieldName() + ":(\"" + host + "\" OR \"" + alias + "\")");
        }
        if (query.filters().language() != null) params.addFilterQuery(language + ":\"" + query.filters().language() + "\"");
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
        final long remaining = budget - (System.nanoTime() - start);
        if (remaining <= 0) return new Result(List.of(), 0, false, true, 0);
        params.setTimeAllowed((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
        final List<SearchCandidate> candidates = new ArrayList<>();
        final Set<String> positiveTerms = Set.copyOf(query.positiveTerms());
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
                for (int ordinal = 0; rows.hasNext(); ordinal++) {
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
                    final String hash = (String) row.getFirstValue(id);
                    final String url = (String) row.getFirstValue(sku);
                    final String firstTitle = (String) row.getFirstValue(title);
                    if (query.filters().indexOnly() && (firstTitle == null || !firstTitle.toLowerCase(Locale.ROOT).startsWith("index of"))) {
                        skipped++;
                        continue;
                    }
                    final Date date = (Date) row.getFirstValue(modified);
                    final Instant timestamp = date == null ? null : date.toInstant();
                    final Document document;
                    try {
                        if (hash == null) throw new IllegalArgumentException("Missing URL hash");
                        document = new Document(hash, url == null ? null : URI.create(url),
                                firstTitle != null && firstTitle.length() > SearchCandidate.MAX_FIELD_CHARS ? null : firstTitle,
                                (String) row.getFirstValue(language), (Integer) row.getFirstValue(length), timestamp,
                                this.facetFields == null ? SearchCandidate.Display.EMPTY : display(row, query, positiveTerms));
                    } catch (final IllegalArgumentException invalidDocument) {
                        skipped++;
                        continue;
                    }
                    final Map<String, EnumMap<Field, TermEvidence>> evidence = new HashMap<>();
                    SearchCandidate.collectEvidence(query, Field.TITLE, row.getFieldValues(title), evidence);
                    SearchCandidate.collectEvidence(query, Field.BODY, row.getFieldValues(body), evidence);
                    SearchCandidate.collectEvidence(query, Field.URL, row.getFieldValues(sku), evidence);
                    candidates.add(new SearchCandidate(query, document, SearchCandidate.Source.LOCAL_SOLR, ordinal, evidence, null));
                }
                return new Result(candidates, matches.matches(), exact && !query.filters().indexOnly(), partial, skipped);
            } finally {
                SolrRequestInfo.clearRequestInfo();
            }
        } catch (final SolrException e) {
            throw new IOException("Local Solr select failed", e);
        }
    }

    private SearchCandidate.Display display(final SolrDocument row, final SearchQuery query, final Set<String> positiveTerms) {
        final Map<String, List<String>> facets = new HashMap<>();
        for (final var field : this.facetFields.entrySet()) {
            final var values = row.getFieldValues(field.getKey());
            if (values == null) continue;
            final Set<String> labels = new LinkedHashSet<>();
            for (final Object value : values) {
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
        String snippet = Objects.toString(row.getFirstValue(CollectionSchema.description_txt.getSolrFieldName()), "");
        int start = 0;
        if (snippet.isBlank()) {
            snippet = body;
            final String prefix = snippet.substring(0, Math.min(4096, snippet.length())).toLowerCase(Locale.ROOT);
            for (final String word : query.positiveTerms()) {
                final int at = prefix.indexOf(word);
                if (at >= 0) { start = Math.max(0, at - 80); break; }
            }
        }
        // Keep a longer passage with the winning document. The feed can then use the same
        // snapshot without another Solr request or a live fetch for each URL.
        String passage = body.substring(0, Math.min(640, body.length())).strip();
        if (body.length() > 640 && !positiveTerms.isEmpty()) {
            final SentenceReader sentences = new SentenceReader(body.substring(0, Math.min(32768, body.length())));
            try {
                final String match = new SnippetExtractor(sentences, positiveTerms, 640).getSnippet();
                if (match != null && !match.isBlank()) passage = match.substring(0, Math.min(640, match.length())).strip();
            } catch (final UnsupportedOperationException noPassage) {
                // Title, URL and analyzer matches need not have a literal match in the stored text.
            } finally {
                sentences.close();
            }
        }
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
        return new SearchCandidate.Display(snippet.substring(start, Math.min(start + 360, snippet.length())),
                Objects.toString(row.getFirstValue(CollectionSchema.content_type.getSolrFieldName()), ""),
                bytes instanceof Number n ? n.longValue() : null, Objects.toString(row.getFirstValue(CollectionSchema.coordinate_p.getSolrFieldName()), ""),
                facets, List.copyOf(media), passage);
    }
}
