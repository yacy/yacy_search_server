// This file is part of YaCy and is licensed under the GNU GPL version 2 or later.
package net.yacy.htroot.ir;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.Set;

import org.apache.solr.common.SolrDocument;

import net.yacy.cora.document.encoding.ASCII;
import net.yacy.cora.document.encoding.UTF8;
import net.yacy.cora.document.id.DigestURL;
import net.yacy.cora.document.id.MultiProtocolURL;
import net.yacy.cora.federate.solr.connector.SolrConnector;
import net.yacy.cora.federate.yacy.CacheStrategy;
import net.yacy.cora.federate.yacy.Distribution;
import net.yacy.cora.protocol.ClientIdentification;
import net.yacy.cora.protocol.HeaderFramework;
import net.yacy.cora.protocol.RequestHeader;
import net.yacy.cora.protocol.ResponseHeader;
import net.yacy.cora.util.CommonPattern;
import net.yacy.cora.util.SpaceExceededException;
import net.yacy.crawler.retrieval.Response;
import net.yacy.crawler.robots.RobotsTxtEntry;
import net.yacy.data.TransactionManager;
import net.yacy.document.Condenser;
import net.yacy.document.Document;
import net.yacy.document.LibraryProvider;
import net.yacy.document.Parser;
import net.yacy.document.SentenceReader;
import net.yacy.document.WordTokenizer;
import net.yacy.kelondro.data.meta.URIMetadataNode;
import net.yacy.kelondro.data.word.Word;
import net.yacy.kelondro.data.word.WordReference;
import net.yacy.kelondro.data.word.WordReferenceRow;
import net.yacy.kelondro.rwi.ReferenceContainer;
import net.yacy.peers.DHTSelection;
import net.yacy.peers.Network;
import net.yacy.peers.Protocol;
import net.yacy.peers.Seed;
import net.yacy.peers.Transmission;
import net.yacy.repository.Blacklist.BlacklistType;
import net.yacy.search.Switchboard;
import net.yacy.search.SwitchboardConstants;
import net.yacy.search.index.Fulltext;
import net.yacy.search.index.Segment;
import net.yacy.search.schema.CollectionConfiguration;
import net.yacy.search.schema.CollectionSchema;
import net.yacy.server.serverObjects;
import net.yacy.server.serverSwitch;

/** Trace an administrator-initiated DHT transfer of selected postings for one fetched document. */
public final class dht_propagation {
    private record Posting(byte[] hash, WordReferenceRow row) { }

    public static serverObjects respond(final RequestHeader header, final serverObjects post, final serverSwitch env) {
        final Switchboard sb = (Switchboard) env;
        final serverObjects prop = new serverObjects();
        if (sb.adminAuthenticated(header) < 2) {
            prop.authenticationRequired();
            return prop;
        }
        final String token = TransactionManager.getTransactionToken(header);
        prop.put(TransactionManager.TRANSACTION_TOKEN_PARAM, token);
        prop.put("url", "");
        prop.put("words", "");
        prop.put("introduce", 0);
        prop.put("message", "");
        prop.put("report", 0);
        if (post == null || !HeaderFramework.METHOD_POST.equals(header.getMethod())) return prop;
        TransactionManager.checkPostTransaction(header, post);
        // Also require the form token for localhost, where the general transaction check has an exemption.
        if (!token.equals(post.get(TransactionManager.TRANSACTION_TOKEN_PARAM, ""))) {
            prop.put("message", "Open the form again to obtain a valid transaction token.");
            return prop;
        }

        final String input = post.get("url", "").trim();
        final String words = post.get("words", "").trim();
        final boolean introduce = post.getBoolean("introduce");
        prop.put("introduce", introduce);
        prop.putXML("url", input);
        prop.putXML("words", words);
        if (input.isEmpty() || words.isEmpty() || words.length() > 512) {
            prop.put("message", "Enter a web URL and up to 512 characters of search words.");
            return prop;
        }
        final Set<String> requested = WordTokenizer.tokenizeSentence(words, Integer.MAX_VALUE).keySet();
        requested.removeIf(word -> word.length() == 1 && SentenceReader.punctuation(word.charAt(0)));
        if (requested.isEmpty()) {
            prop.put("message", "No search words were found in the form.");
            return prop;
        }

        if (sb.peers == null || sb.index == null) {
            prop.put("message", "The peer directory or local index is unavailable.");
            return prop;
        }

        final long start = System.nanoTime();
        try {
            final DigestURL submitted = new DigestURL(input);
            checkSource(sb, submitted);
            final Response response = sb.loader.load(sb.loader.request(submitted, true, true), CacheStrategy.NOCACHE,
                    BlacklistType.CRAWLER, ClientIdentification.yacyInternetCrawlerAgent);
            if (response == null || response.getResponseHeader() == null || !response.validResponseStatus()) {
                throw new IOException("No indexable HTTP response.");
            }
            if (response.profile() == null) throw new IOException("The loader has no active crawl profile.");
            final DigestURL url = response.url();
            if (!url.equals(submitted)) checkSource(sb, url);
            final ResponseHeader headers = response.getResponseHeader();
            final String robots = headers.getXRobotsTag();
            if (robots.contains("noindex") || robots.contains("none")) throw new IOException("The HTTP robots directive excludes indexing.");
            final Document[] parsed = response.parse();
            if (parsed == null || parsed.length == 0) throw new IOException("The parser returned no document.");

            final Map<Seed, List<Posting>> batches = new LinkedHashMap<>();
            Document document = null;
            try {
                document = Document.mergeDocuments(url, response.getMimeType(), parsed);
                if (document == null || document.indexingDenied()) throw new IOException("The document is missing or excludes indexing.");
                if (!document.dc_source().equals(url)) throw new IOException("The parsed document has a different source URL.");
                final byte[] urlHash = url.hash();
                final Fulltext fulltext = sb.index.fulltext();
                final CollectionConfiguration schema = fulltext.getDefaultConfiguration();
                final Condenser condenser = new Condenser(document, response.profile().scraper(), true, true,
                        LibraryProvider.dymLib, true, schema.contains(CollectionSchema.dates_in_content_dts), response.profile().timezoneOffset());
                condenser.excludeWords(Switchboard.stopwords);
                final String normalized = url.toNormalform(true);
                final String language = Segment.votedLanguage(url, normalized, document, condenser);
                final long now = System.currentTimeMillis();
                final Date headerDate = headers.lastModified();
                final long modified = Math.min(document.getLastModified().getTime(), Math.min(now, headerDate == null ? now : headerDate.getTime()));
                // Segment.storeDocument uses this same prototype and fills in each term with setWord().
                final WordReferenceRow prototype = new WordReferenceRow(urlHash, normalized.length(),
                        MultiProtocolURL.urlComps(url.toNormalform(false)).length, CommonPattern.SPACES.split(document.dc_title()).length,
                        condenser.RESULT_NUMB_WORDS, condenser.RESULT_NUMB_SENTENCES, modified, now, UTF8.getBytes(language),
                        Response.docType(document.dc_format()), document.inboundLinks().size(), document.outboundLinks().size());

                final int partition = sb.peers.scheme.verticalDHTPosition(urlHash);
                final int redundancy = sb.peers.redundancy();
                prop.put("report", 1);
                prop.putXML("report_url", normalized);
                prop.putXML("report_title", document.dc_title());
                prop.put("report_hash", ASCII.String(urlHash));
                prop.put("report_partition", partition);
                prop.put("report_redundancy", redundancy);
                prop.put("report_terms", 0);
                prop.put("report_peers", 0);
                prop.put("report_stats", 0);
                prop.put("report_metadata", "No metadata prepared for transfer.");
                prop.put("report_resource", 0);
                int matched = 0;
                int terms = 0;
                for (final String term : requested) {
                    final String key = "report_terms_" + terms++ + "_";
                    prop.putXML(key + "term", term);
                    prop.put(key + "route", "");
                    prop.put(key + "row", "");
                    prop.put(key + "attributes", "");
                    final Word word = condenser.words().get(term);
                    if (Switchboard.stopwords.contains(term)) {
                        prop.put(key + "status", "Excluded stopword");
                    } else if (word == null || (word.posInText == 0 && !word.flags.get(WordReferenceRow.flag_app_dc_title)
                            && !word.flags.get(WordReferenceRow.flag_app_emphasized))) {
                        prop.put(key + "status", "No indexed occurrence in the body, title or headings");
                    } else {
                        matched++;
                        final byte[] hash = Word.word2hash(term);
                        prototype.setWord(word);
                        final Posting posting = new Posting(hash, prototype.clone());
                        final long position = sb.peers.scheme.verticalDHTPosition(hash, partition);
                        final List<Seed> targets = DHTSelection.selectDHTDistributionTargets(sb.peers, hash, 3, redundancy)[partition];
                        final List<String> peers = new ArrayList<>(targets.size());
                        for (final Seed peer : targets) {
                            if (peer.hash.equals(sb.peers.mySeed().hash)) continue;
                            batches.computeIfAbsent(peer, ignored -> new ArrayList<>()).add(posting);
                            peers.add(peer.hash);
                        }
                        prop.put(key + "status", peers.isEmpty() ? "Matched, no eligible remote target" : "Matched");
                        prop.putXML(key + "route", ASCII.String(hash) + " → " + ASCII.String(Distribution.positionToHash(position))
                                + " → " + String.join(", ", peers));
                        final WordReferenceRow row = posting.row();
                        prop.putXML(key + "row", row.toPropertyForm());
                        prop.putXML(key + "attributes", "Hits " + row.hitcount() + " · text position " + row.posintext()
                                + " · phrase " + row.posofphrase() + " · position in phrase " + row.posinphrase()
                                + " · title match " + row.flags().get(WordReferenceRow.flag_app_dc_title));
                    }
                }
                prop.put("report_terms", terms);
                if (matched == 0 || batches.isEmpty()) {
                    prop.put("message", matched == 0 ? "No requested words qualified for distribution." : "No remote target qualified for these postings.");
                    return prop;
                }
                if (!sb.getConfigBool(SwitchboardConstants.NETWORK_UNIT_DHT, true)
                        || !sb.getConfigBool(SwitchboardConstants.INDEX_DIST_ALLOW, false)) {
                    prop.put("message", "Outgoing DHT distribution is disabled. The table shows the computed routes.");
                    return prop;
                }

                // transferURL reads metadata from this segment if the receiving peer requests it.
                final SolrConnector connector = fulltext.getDefaultConnector();
                if (connector == null || connector.isClosed()) throw new IOException("The local full-text index is unavailable.");
                final SolrDocument existing = connector.getDocumentById(ASCII.String(urlHash));
                final URIMetadataNode metadata;
                if (existing == null) {
                    fulltext.putDocument(schema.yacy2solr(sb.index, response.profile().collections(), headers, document, condenser,
                            null, language, false, null, response.profile().handle()));
                    connector.commit(true);
                    metadata = fulltext.getMetadata(urlHash);
                    if (metadata == null) throw new IOException("The newly indexed document is unavailable for metadata transfer.");
                    prop.put("report_metadata", "Stored the fetched document in the local full-text index for metadata requests.");
                } else {
                    metadata = new URIMetadataNode(existing);
                    prop.put("report_metadata", "Using the existing local index record for metadata requests.");
                }
                if (!metadata.url().equals(url)) throw new IOException("The indexed metadata belongs to another URL.");
                final String resource = metadata.toString();
                if (resource == null || resource.indexOf(0) >= 0) throw new IOException("The indexed metadata cannot be serialized for this transfer.");
                prop.put("report_resource", 1);
                prop.putXML("report_resource_record", resource);
            } finally {
                for (final Document part : parsed) if (part != null && part != document) part.close();
                if (document != null) document.close();
            }

            // Use the same transport settings as Switchboard's DHT dispatcher.
            final Transmission transmission = new Transmission(sb, Network.log, true, 10000);
            final long distributionStart = System.nanoTime();
            final boolean preferHttps = sb.getConfigBool(SwitchboardConstants.NETWORK_PROTOCOL_HTTPS_PREFERRED,
                    SwitchboardConstants.NETWORK_PROTOCOL_HTTPS_PREFERRED_DEFAULT);
            if (introduce) sb.updateMySeed();
            final LongSummaryStatistics times = new LongSummaryStatistics();
            int peers = 0;
            int succeeded = 0;
            int acknowledgedRows = 0;
            for (final Map.Entry<Seed, List<Posting>> batch : batches.entrySet()) {
                final Seed target = batch.getKey();
                final String key = "report_peers_" + peers++ + "_";
                prop.putXML(key + "peer", target.getName() + " (" + target.hash + ")");
                prop.put(key + "elapsed", "—");
                prop.put(key + "payload", "");
                prop.put(key + "hello", 0);
                try {
                    final Transmission.Chunk chunk = transmission.newChunk(target);
                    for (final Posting posting : batch.getValue()) {
                        final ReferenceContainer<WordReference> container = ReferenceContainer.emptyContainer(Segment.wordReferenceFactory, posting.hash(), 1);
                        container.add(posting.row());
                        chunk.add(container);
                    }
                    // Chunk.add drops references whose URL metadata disappeared. Show its actual payload.
                    final StringBuilder payload = new StringBuilder();
                    int rows = 0;
                    for (final ReferenceContainer<WordReference> container : chunk) {
                        final Iterator<WordReference> entries = container.entries();
                        while (entries.hasNext()) {
                            payload.append(ASCII.String(container.getTermHash())).append(entries.next().toPropertyForm()).append('\n');
                            rows++;
                        }
                    }
                    if (rows == 0) {
                        prop.put(key + "status", "Skipped because no references passed the metadata check");
                        continue;
                    }
                    prop.putXML(key + "payload", payload.toString());
                    if (introduce) {
                        final long helloStart = System.nanoTime();
                        prop.put(key + "hello", 1);
                        final Set<String> addresses = target.getIPs();
                        String result = "No advertised address";
                        if (!addresses.isEmpty()) {
                            try {
                                final MultiProtocolURL endpoint = target.getPublicMultiprotocolURL(addresses.iterator().next(), preferHttps);
                                final Map<String, String> reply = Protocol.hello(sb.peers.mySeed(), sb.peers.peerActions, endpoint, target.hash);
                                result = reply == null ? "No usable hello reply" : "Target classified this sender as " + reply.get(Seed.YOURTYPE);
                            } catch (final IOException | RuntimeException e) {
                                result = "Hello failed — " + e.getMessage();
                            }
                        }
                        prop.putXML(key + "hello_result", result);
                        prop.put(key + "hello_elapsed", milliseconds(System.nanoTime() - helloStart));
                    }
                    final long sendStart = System.nanoTime();
                    final boolean accepted;
                    try {
                        accepted = chunk.transmit();
                    } finally {
                        final long elapsed = System.nanoTime() - sendStart;
                        times.accept(elapsed);
                        prop.put(key + "elapsed", milliseconds(elapsed));
                    }
                    if (accepted) {
                        succeeded++;
                        acknowledgedRows += rows;
                    }
                    prop.put(key + "status", accepted ? "Peer transfer acknowledged" : "Transfer failed (see the DHT log)");
                } catch (final SpaceExceededException | RuntimeException e) {
                    prop.putXML(key + "status", "Peer batch failed — " + e.getMessage());
                }
            }
            prop.put("report_peers", peers);
            prop.put("report_stats", 1);
            prop.put("report_stats_attempted", times.getCount());
            prop.put("report_stats_ok", succeeded);
            prop.put("report_stats_rows", acknowledgedRows);
            prop.put("report_stats_total", milliseconds(System.nanoTime() - distributionStart));
            prop.put("report_stats_min", times.getCount() == 0 ? "—" : milliseconds(times.getMin()));
            prop.put("report_stats_mean", times.getCount() == 0 ? "—" : milliseconds(times.getAverage()));
            prop.put("report_stats_max", times.getCount() == 0 ? "—" : milliseconds(times.getMax()));
        } catch (final IOException | Parser.Failure e) {
            prop.putXML("message", e.getMessage());
        } catch (final RuntimeException e) {
            Network.log.warn("DHT propagation could not complete", e);
            prop.putXML("message", "Propagation could not complete — " + e.getMessage());
        } finally {
            prop.put("report_elapsed", milliseconds(System.nanoTime() - start));
        }
        return prop;
    }

    private static void checkSource(final Switchboard sb, final DigestURL url) throws IOException {
        if ((!url.isHTTP() && !url.isHTTPS()) || url.getHost() == null || url.getUserInfo() != null) {
            throw new IOException("Use an HTTP or HTTPS URL without embedded credentials.");
        }
        final String rejected = sb.crawlStacker.urlInAcceptedDomain(url);
        if (rejected != null) throw new IOException(rejected);
        final RobotsTxtEntry robots = sb.robots.getEntry(url, ClientIdentification.yacyInternetCrawlerAgent);
        if (robots != null && robots.isDisallowed(url)) throw new IOException("robots.txt disallows this URL.");
    }

    private static String milliseconds(final double nanos) {
        return String.format(Locale.ROOT, "%.2f", nanos / 1_000_000.0);
    }
}
