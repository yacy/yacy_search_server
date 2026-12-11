// SPDX-License-Identifier: GPL-2.0-or-later
package net.yacy.ir;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.response.SolrQueryResponse;

import net.yacy.cora.document.encoding.ASCII;
import net.yacy.cora.document.id.DigestURL;
import net.yacy.cora.federate.solr.connector.RemoteSolrConnector;
import net.yacy.cora.federate.solr.instance.RemoteInstance;
import net.yacy.cora.federate.yacy.Distribution;
import net.yacy.cora.protocol.Domains;
import net.yacy.cora.util.Memory;
import net.yacy.kelondro.data.word.Word;
import net.yacy.kelondro.util.MemoryControl;
import net.yacy.peers.DHTSelection;
import net.yacy.peers.Seed;
import net.yacy.peers.SeedDB;
import net.yacy.repository.Blacklist.BlacklistType;
import net.yacy.search.Switchboard;
import net.yacy.search.SwitchboardConstants;
import net.yacy.search.schema.CollectionSchema;

/** Search the extra Solr peers chosen by the classic YaCy selector. */
public final class RemoteSolrRetrieval {
    private static final long MAX_RESPONSE_BYTES = 4L * 1024 * 1024;
    private final Switchboard sb;
    private final SolrRetrieval solr;

    public RemoteSolrRetrieval(final Switchboard sb, final SolrRetrieval solr) {
        this.sb = sb;
        this.solr = solr;
    }

    record Target(Distribution scheme, String peerHash) { }

    List<Target> plan(final SearchQuery query, final Set<String> dhtTargets, final int limit) {
        // The legacy extra-peer selector draws from the public peer directory.
        if (limit == 0 || !enabled() || query.positiveTerms().isEmpty() || query.filters().collection() != null) return List.of();
        final SeedDB network = this.sb.peers;
        if (network == null || !network.mySeedIsDefined()) return List.of();
        final Seed self = network.mySeed();
        final Set<String> localAddresses = self.getIPs();
        final Set<Seed> omit = new HashSet<>();
        omit.add(self);
        for (final String hash : dhtTargets) {
            final Seed seed = network.getConnected(hash);
            if (seed != null) omit.add(seed);
        }
        final var hashes = Word.words2hashesHandles(query.positiveTerms());
        final List<Target> targets = new ArrayList<>();
        for (final Seed seed : DHTSelection.selectExtraTargets(network, hashes, 3, omit, limit, ThreadLocalRandom.current())) {
            if (!self.hash.equals(seed.hash) && !seed.getIPs().isEmpty() && !seed.clash(localAddresses)) {
                targets.add(new Target(network.scheme, seed.hash));
            }
        }
        return targets;
    }

    SolrRetrieval.Result fetch(final SearchQuery query, final Target target, final int rows, final int millis,
            final int partitions) throws IOException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        final SeedDB network = this.sb.peers;
        if (!enabled() || network == null || network.scheme != target.scheme() || !network.mySeedIsDefined()) {
            throw new IOException("Remote Solr is unavailable in the current network");
        }
        final Seed peer = network.getConnected(target.peerHash());
        final Seed self = network.mySeed();
        if (peer == null || self.hash.equals(peer.hash) || peer.clash(self.getIPs()) || !peer.getFlagSolrAvailable()
                || Switchboard.urlBlacklist == null || this.sb.crawlStacker == null) {
            throw new IOException("Remote Solr peer is unavailable");
        }
        final var params = this.solr.select(query, 0, rows, Set.of()).params();
        params.set("partitions", partitions);
        params.addField(CollectionSchema.httpstatus_i.getSolrFieldName());
        if (query.filters().filetype() != null) params.addField(CollectionSchema.url_file_ext_s.getSolrFieldName());
        final boolean https = this.sb.getConfigBool(SwitchboardConstants.REMOTESEARCH_HTTPS_PREFERRED,
                SwitchboardConstants.REMOTESEARCH_HTTPS_PREFERRED_DEFAULT);
        final boolean trustSelfSigned = this.sb.getConfigBool(SwitchboardConstants.FEDERATED_SERVICE_SOLR_INDEXING_AUTHENTICATED_ALLOW_SELF_SIGNED,
                SwitchboardConstants.FEDERATED_SERVICE_SOLR_INDEXING_AUTHENTICATED_ALLOW_SELF_SIGNED_DEFAULT);
        final boolean binary = peer.getVersion() >= 1.63 && this.sb.getConfigBool(SwitchboardConstants.REMOTE_SOLR_BINARY_RESPONSE_ENABLED,
                SwitchboardConstants.REMOTE_SOLR_BINARY_RESPONSE_ENABLED_DEFAULT);
        IOException failure = new IOException("No remote Solr address for peer " + peer.hash);
        QueryResponse response = null;
        for (final String address : peer.getIPs()) {
            if (Domains.isThisHostIP(Domains.dnsResolve(address))) continue;
            final int remaining = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining < 1 || Thread.currentThread().isInterrupted()) throw new SocketTimeoutException("Remote Solr budget exhausted");
            final int timeout = Math.min(remaining, Math.max(1,
                    this.sb.getConfigInt(SwitchboardConstants.FEDERATED_SERVICE_SOLR_INDEXING_TIMEOUT, 6000)));
            params.setTimeAllowed(timeout);
            try {
                final RemoteInstance instance = new RemoteInstance(peer.getPublicURL(address, https), null, "solr",
                        timeout, trustSelfSigned, MAX_RESPONSE_BYTES, false);
                final String workerName = Thread.currentThread().getName();
                try {
                    final RemoteSolrConnector connector = new RemoteSolrConnector(instance, binary, "solr");
                    response = connector.getResponseByParams(params);
                } finally {
                    // The instance owns the HTTP client, including the connector's SolrClient.
                    instance.close();
                    Thread.currentThread().setName(workerName);
                }
                if (response.getResults() != null) break;
                failure = new IOException("Remote Solr select returned no document list");
            } catch (final IOException e) {
                failure = e;
            }
        }
        if (response == null || response.getResults() == null) throw failure;
        if (this.sb.peers != network || network.scheme != target.scheme() || this.sb.isRobinsonMode()) {
            throw new IOException("Network changed during remote Solr search");
        }
        final var documents = response.getResults();
        boolean partial = !SolrQueryResponse.haveCompleteResults(response.getResponseHeader());
        final var source = new SearchCandidate.Source(SearchCandidate.Backend.REMOTE_SOLR, peer.hash);
        final var decoder = this.solr.new RowDecoder(query, source);
        final var filters = query.filters();
        final List<SearchCandidate> candidates = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        int skipped = 0;
        for (int ordinal = 0; ordinal < Math.min(rows, documents.size()); ordinal++) {
            if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) {
                partial = true;
                break;
            }
            final var row = documents.get(ordinal);
            if (row == null) {
                skipped++;
                continue;
            }
            try {
                final Object sku = row.getFirstValue(CollectionSchema.sku.getSolrFieldName());
                if (!(sku instanceof String urlText) || urlText.length() > SearchCandidate.MAX_FIELD_CHARS) {
                    skipped++;
                    continue;
                }
                final var url = new DigestURL(urlText);
                final String hash = ASCII.String(url.hash());
                if (!hash.equals(row.getFirstValue(CollectionSchema.id.getSolrFieldName())) || seen.contains(hash)
                        || url.getUserInfo() != null || !(url.isHTTP() || url.isHTTPS() || url.isFTP())
                        || !Integer.valueOf(200).equals(row.getFirstValue(CollectionSchema.httpstatus_i.getSolrFieldName()))
                        || (filters.site() != null && !filters.site().equalsIgnoreCase(url.getHost()) && !filters.siteAlias().equalsIgnoreCase(url.getHost()))
                        || (filters.language() != null && !filters.language().equalsIgnoreCase(
                                (String) row.getFirstValue(CollectionSchema.language_s.getSolrFieldName())))
                        || (filters.filetype() != null && !filters.filetype().equalsIgnoreCase(
                                (String) row.getFirstValue(CollectionSchema.url_file_ext_s.getSolrFieldName())))
                        || Switchboard.urlBlacklist.isListed(BlacklistType.SEARCH, url)
                        || this.sb.crawlStacker.urlInAcceptedDomain(url) != null) {
                    skipped++;
                    continue;
                }
                final SearchCandidate candidate = decoder.decode(row, ordinal);
                if (candidate == null) skipped++;
                else {
                    seen.add(hash);
                    candidates.add(candidate);
                }
            } catch (final MalformedURLException | IllegalArgumentException | ClassCastException e) {
                skipped++;
            }
        }
        final boolean exact = !partial && Boolean.TRUE.equals(documents.getNumFoundExact()) && !query.filters().indexOnly();
        return new SolrRetrieval.Result(candidates, Math.max(documents.getNumFound(), documents.size()), exact, partial, skipped);
    }

    private boolean enabled() {
        return !this.sb.isRobinsonMode() && !this.sb.getConfigBool(SwitchboardConstants.DEBUG_SEARCH_REMOTE_SOLR_OFF, false)
                && !MemoryControl.shortStatus()
                && Memory.getSystemLoadAverage() <= this.sb.getConfigFloat(SwitchboardConstants.REMOTESEARCH_MAXLOAD_SOLR,
                        SwitchboardConstants.REMOTESEARCH_MAXLOAD_SOLR_DEFAULT);
    }
}
