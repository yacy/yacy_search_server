// This file is part of YaCy and is licensed under the GNU GPL version 2 or later.
package net.yacy.htroot.ir;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import org.apache.http.entity.mime.content.ContentBody;

import net.yacy.cora.document.encoding.ASCII;
import net.yacy.cora.document.encoding.UTF8;
import net.yacy.cora.document.id.MultiProtocolURL;
import net.yacy.cora.federate.yacy.Distribution;
import net.yacy.cora.order.Digest;
import net.yacy.cora.protocol.Domains;
import net.yacy.cora.protocol.HeaderFramework;
import net.yacy.cora.protocol.RequestHeader;
import net.yacy.cora.util.SpaceExceededException;
import net.yacy.data.TransactionManager;
import net.yacy.ir.DHTPeerResponse;
import net.yacy.kelondro.data.meta.URIMetadataNode;
import net.yacy.kelondro.data.word.Word;
import net.yacy.kelondro.data.word.WordReference;
import net.yacy.kelondro.data.word.WordReferenceVars;
import net.yacy.kelondro.rwi.ReferenceContainer;
import net.yacy.kelondro.util.MapTools;
import net.yacy.peers.DHTSelection;
import net.yacy.peers.Protocol;
import net.yacy.peers.Seed;
import net.yacy.repository.Blacklist.BlacklistType;
import net.yacy.search.Switchboard;
import net.yacy.search.SwitchboardConstants;
import net.yacy.search.index.Segment;
import net.yacy.search.query.QueryGoal;
import net.yacy.search.query.QueryParams;
import net.yacy.search.ranking.RankingProfile;
import net.yacy.search.ranking.ReferenceOrder;
import net.yacy.server.serverObjects;
import net.yacy.server.serverSwitch;
import net.yacy.utils.crypt;

/** An isolated, read-only trace of a primary remote RWI search. */
public final class dht_debugger {
    private static final int MAX_PEERS = 8;
    private static final int RESULT_COUNT = 10;

    private record Hit(URIMetadataNode page, String source) { }

    public static serverObjects respond(final RequestHeader header, final serverObjects post, final serverSwitch env) {
        final Switchboard sb = (Switchboard) env;
        final serverObjects prop = new serverObjects();
        if (sb.adminAuthenticated(header) < 2) {
            prop.authenticationRequired();
            return prop;
        }
        prop.put(TransactionManager.TRANSACTION_TOKEN_PARAM, TransactionManager.getTransactionToken(header));
        prop.put("message", "");
        prop.put("query", "");
        prop.put("trace", 0);
        if (post == null || !HeaderFramework.METHOD_POST.equals(header.getMethod())) return prop;
        TransactionManager.checkPostTransaction(header, post);
        final String query = post.get("query", "").trim();
        if (query.length() > 256) {
            prop.put("message", "The query exceeds the 256-character limit.");
            return prop;
        }
        prop.putXML("query", query);
        final QueryGoal goal = new QueryGoal(query);
        if (goal.getIncludeHashes().isEmpty() || goal.isCatchall()
                || goal.getIncludeSize() + goal.getExcludeSize() > 8) {
            prop.put("message", "Enter at least one included word and at most eight distinct terms. A catch-all has no word to route.");
            return prop;
        }

        prop.put("trace", 1);
        int terms = 0;
        final Set<String> included = goal.getIncludeWordsSet();
        for (final Set<String> words : List.of(included, goal.getExcludeWordsSet())) {
            for (final String word : words) {
                final String key = "trace_terms_" + terms++ + "_";
                final byte[] hash = Word.word2hash(word);
                prop.putXML(key + "word", word);
                prop.put(key + "role", words == included ? "include" : "exclude");
                prop.put(key + "md5", Digest.encodeMD5Hex(word.toLowerCase(Locale.ENGLISH)));
                prop.put(key + "hash", ASCII.String(hash));
                prop.put(key + "position", Distribution.horizontalDHTPosition(hash));
            }
        }
        prop.put("trace_terms", terms);
        final String include = QueryParams.hashSet2hashString(goal.getIncludeHashes());
        final String exclude = QueryParams.hashSet2hashString(goal.getExcludeHashes());
        final RankingProfile profile = sb.getRanking();
        prop.put("trace_include", include);
        prop.put("trace_exclude", exclude);
        prop.putXML("trace_profile", profile.toExternalString());
        prop.put("trace_routes", 0);
        prop.put("trace_requests", 0);
        prop.put("trace_results", 0);
        prop.put("trace_ranked", 0);
        prop.put("trace_window", 0);
        prop.put("trace_partitions", 0);
        if (sb.peers == null || sb.peers.sizeConnected() == 0 || sb.peers.mySeed() == null) {
            prop.put("message", "No connected peers are available. No requests were sent.");
            return prop;
        }

        final Seed self = sb.peers.mySeed();
        final int redundancy = sb.peers.redundancy();
        prop.put("trace_window", redundancy);
        prop.put("trace_partitions", sb.peers.scheme.verticalPartitions());
        final Map<String, Seed> targets = new LinkedHashMap<>();
        int routes = 0;
        for (final byte[] hash : goal.getIncludeHashes()) {
            final List<Seed>[] partitions = DHTSelection.selectDHTDistributionTargets(sb.peers, hash, 3, redundancy);
            for (int p = 0; p < partitions.length; p++) {
                final String key = "trace_routes_" + routes++ + "_";
                final long position = sb.peers.scheme.verticalDHTPosition(hash, p);
                prop.put(key + "hash", ASCII.String(hash));
                prop.put(key + "partition", p);
                prop.put(key + "position", position);
                prop.put(key + "start", ASCII.String(Distribution.positionToHash(position)));
                final List<String> decisions = new ArrayList<>();
                for (final Seed peer : partitions[p]) {
                    final String reason;
                    if (isLocalPeer(peer, self, peer.getIPs())) {
                        reason = "local identity or address";
                    } else if (peer.getIPs().isEmpty() || peer.getWordCount() < 1) {
                        reason = "no address or no advertised words";
                    } else if (targets.containsKey(peer.hash)) {
                        reason = "already selected";
                    } else if (targets.size() == MAX_PEERS) {
                        reason = "peer limit reached";
                    } else {
                        targets.put(peer.hash, peer);
                        reason = "selected";
                    }
                    decisions.add(peer.hash + " (" + peer.getName() + "), age " + peer.getAge()
                            + " d, " + peer.getWordCount() + " words — " + reason);
                }
                prop.putXML(key + "decisions", decisions.isEmpty() ? "No eligible seed in this window" : String.join("\n", decisions));
            }
        }
        prop.put("trace_routes", routes);
        prop.put("trace_requests", targets.size());
        final Map<String, Hit> hits = new LinkedHashMap<>();
        final boolean https = sb.getConfigBool(SwitchboardConstants.REMOTESEARCH_HTTPS_PREFERRED,
                SwitchboardConstants.REMOTESEARCH_HTTPS_PREFERRED_DEFAULT);
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        int requests = 0;
        for (final Seed peer : targets.values()) {
            final String key = "trace_requests_" + requests++ + "_";
            prop.putXML(key + "peer", peer.getName() + " (" + peer.hash + ")");
            prop.put(key + "endpoint", "");
            final StringBuilder evidence = new StringBuilder();
            final StringBuilder resources = new StringBuilder();
            final long start = System.nanoTime();
            try {
                final int timeout = (int) Math.min(5000, TimeUnit.NANOSECONDS.toMillis(deadline - start));
                if (timeout <= 0 || Thread.currentThread().isInterrupted()) throw new IOException("Request budget exhausted before dispatch");
                final Set<String> addresses = peer.getIPs();
                if (addresses.isEmpty() || isLocalPeer(peer, self, addresses)) {
                    throw new IOException("Peer address unavailable or local at dispatch");
                }
                final MultiProtocolURL base = peer.getPublicMultiprotocolURL(addresses.iterator().next(), https);
                final String path = "/yacy/search.html";
                prop.putXML(key + "endpoint", new MultiProtocolURL(base, path).toNormalform(true));
                final String salt = crypt.randomSalt();
                final Map<String, ContentBody> parts = Protocol.basicRequestParts(sb, peer.hash, salt);
                parts.put("myseed", UTF8.StringBody(self.genSeedStr(salt)));
                parts.put("query", UTF8.StringBody(include));
                parts.put("exclude", UTF8.StringBody(exclude));
                parts.put("count", UTF8.StringBody(Integer.toString(RESULT_COUNT)));
                parts.put("time", UTF8.StringBody("3000"));
                parts.put("partitions", UTF8.StringBody(Integer.toString(targets.size())));
                parts.put("abstracts", UTF8.StringBody("auto"));
                parts.put("language", UTF8.StringBody("en"));
                parts.put("profile", UTF8.StringBody(crypt.simpleEncode(profile.toExternalString())));

                final Protocol.Post peerPost = new Protocol.Post(base, peer.hash, path, parts, timeout);
                final Map<String, String> reply = DHTPeerResponse.parseTable(peerPost.getResult(), start + TimeUnit.MILLISECONDS.toNanos(timeout));
                final int count = Integer.parseInt(reply.get("count"));
                final int joined = Integer.parseInt(reply.get("joincount"));
                if (count < 0 || joined < 0) throw new IOException("Negative result count");
                evidence.append("joincount=").append(joined).append("  count=").append(count)
                        .append("  searchtime=").append(reply.getOrDefault("searchtime", "unreported")).append(" ms\n");
                for (final byte[] hash : goal.getIncludeHashes()) {
                    final String term = ASCII.String(hash);
                    evidence.append("indexcount.").append(term).append('=').append(reply.getOrDefault("indexcount." + term, "unreported")).append('\n');
                    final String index = reply.get("indexabstract." + term);
                    if (index != null) evidence.append("indexabstract.").append(term).append('=').append(index).append('\n');
                }
                if (count > RESULT_COUNT) evidence.append("Surplus resources beyond the requested ten were ignored.\n");
                for (int n = 0; n < Math.min(count, RESULT_COUNT); n++) {
                    final String resource = "resource" + n;
                    evidence.append(resource).append(' ');
                    try {
                        final String line = reply.get(resource);
                        if (line != null) resources.append(resource).append('=').append(line).append('\n');
                        if (line == null || !line.startsWith("{") || !line.endsWith("}")) throw new IOException("missing or malformed resource");
                        final Properties fields = MapTools.s2p(line.substring(1, line.length() - 1));
                        final URIMetadataNode page = new URIMetadataNode(fields, "dht");
                        final String hash = ASCII.String(page.hash());
                        evidence.append(hash).append("  peer score=").append(fields.getProperty("score", "unreported")).append("  ");
                        if (page.word() == null) throw new IOException("missing word reference (wi)");
                        if (!hash.equals(fields.getProperty("hash")) || !Arrays.equals(page.word().urlhash(), page.hash())) {
                            throw new IOException("advertised, reference and metadata URL hashes disagree");
                        }
                        if (Switchboard.urlBlacklist.isListed(BlacklistType.SEARCH, page.url())) throw new IOException("search blacklist");
                        final String rejection = sb.crawlStacker.urlInAcceptedDomain(page.url());
                        if (rejection != null) throw new IOException(rejection);
                        final String source = peer.hash + " / " + resource;
                        final Hit previous = hits.putIfAbsent(hash, new Hit(page, source));
                        evidence.append(previous == null ? "accepted" : "duplicate of " + previous.source()).append('\n');
                    } catch (final IOException | RuntimeException e) {
                        evidence.append("skipped — ").append(e.getMessage()).append('\n');
                    }
                }
            } catch (final IOException | RuntimeException e) {
                evidence.append("Request failed — ").append(e.getMessage());
            }
            prop.putXML(key + "evidence", evidence.toString());
            prop.putXML(key + "resources", resources.toString());
            prop.put(key + "elapsed", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }

        if (hits.isEmpty()) {
            prop.put("message", targets.isEmpty() ? "No remote peer qualified." : "No rankable word references were received.");
            return prop;
        }
        final ReferenceOrder order = new ReferenceOrder(profile, "en");
        try {
            final ReferenceContainer<WordReference> references = new ReferenceContainer<>(Segment.wordReferenceFactory, goal.getIncludeHashes().iterator().next(), hits.size());
            for (final Hit hit : hits.values()) references.add(hit.page().word());
            final BlockingQueue<WordReferenceVars> normalized = order.normalizeWith(references, Long.MAX_VALUE, false);
            final List<WordReferenceVars> rows = new ArrayList<>(hits.size());
            WordReferenceVars row;
            while ((row = normalized.poll(5, TimeUnit.SECONDS)) != WordReferenceVars.poison) {
                if (row == null) throw new IOException("Timed out normalizing word references");
                rows.add(row);
            }
            if (rows.size() != hits.size()) throw new IOException("Incomplete ranking batch");
            // Score only after normalization has finished collecting batch ranges and host counts.
            for (final WordReferenceVars ref : rows) hits.get(ASCII.String(ref.urlhash())).page().setScore(order.cardinal(ref));
            final List<Hit> ranked = new ArrayList<>(hits.values());
            ranked.sort(Comparator.<Hit>comparingLong(hit -> hit.page().score()).reversed()
                    .thenComparing(hit -> ASCII.String(hit.page().hash())));
            int results = 0;
            for (final Hit hit : ranked) {
                final String key = "trace_results_" + results++ + "_";
                final URIMetadataNode page = hit.page();
                final WordReferenceVars ref = page.word();
                prop.put(key + "rank", results);
                prop.put(key + "score", page.score());
                prop.putXML(key + "source", hit.source());
                prop.put(key + "hash", ASCII.String(page.hash()));
                prop.putXML(key + "url", page.url().toNormalform(true));
                prop.putXML(key + "title", page.dc_title());
                prop.putXML(key + "snippet", page.snippet());
                prop.putXML(key + "row", ref.toPropertyForm());
                prop.put(key + "hits", ref.hitcount());
                prop.put(key + "tf", Double.toString(ref.termFrequency()));
                prop.put(key + "distance", ref.distance());
                prop.put(key + "authority", order.authority(ref.hosthash()));
            }
            prop.put("trace_results", results);
            prop.put("trace_ranked", results);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            prop.put("message", "Ranking interrupted.");
        } catch (final IOException | SpaceExceededException e) {
            prop.putXML("message", "Ranking failed — " + e.getMessage());
        }
        return prop;
    }

    private static boolean isLocalPeer(final Seed peer, final Seed self, final Set<String> addresses) {
        return self.hash.equals(peer.hash) || peer.clash(self.getIPs())
                || addresses.stream().map(Domains::dnsResolve).anyMatch(Domains::isThisHostIP);
    }
}
