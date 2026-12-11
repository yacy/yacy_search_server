/**
 *  yacysearch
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

package net.yacy.htroot.ir;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.eclipse.jetty.http.QuotedQualityCSV;
import org.json.JSONArray;
import org.json.JSONObject;

import net.yacy.cora.document.encoding.ASCII;
import net.yacy.cora.document.id.DigestURL;
import net.yacy.cora.federate.solr.SolrType;
import net.yacy.cora.federate.solr.connector.EmbeddedSolrConnector;
import net.yacy.cora.protocol.Domains;
import net.yacy.cora.protocol.HeaderFramework;
import net.yacy.cora.protocol.RequestHeader;
import net.yacy.cora.protocol.ResponseHeader;
import net.yacy.crawler.data.Cache;
import net.yacy.data.URLLicense;
import net.yacy.document.LibraryProvider;
import net.yacy.http.servlets.TemplateProcessingException;
import net.yacy.http.servlets.YaCyDefaultServlet;
import net.yacy.ir.DHTRetrieval;
import net.yacy.ir.DisplayedResultCrawler;
import net.yacy.ir.RemoteSolrRetrieval;
import net.yacy.ir.SearchCandidate;
import net.yacy.ir.SearchExecution;
import net.yacy.ir.SearchQuery;
import net.yacy.ir.SearchSessions;
import net.yacy.ir.SolrRetrieval;
import net.yacy.repository.Blacklist.BlacklistType;
import net.yacy.search.SearchAccessRateConstants;
import net.yacy.search.Switchboard;
import net.yacy.search.SwitchboardConstants;
import net.yacy.search.schema.CollectionSchema;
import net.yacy.server.serverObjects;
import net.yacy.server.serverSwitch;
import net.yacy.server.servletProperties;
import net.yacy.utils.crypt;
import net.yacy.utils.nxTools;
import net.yacy.visualization.ImageViewer;

/** The HTML shell and same-origin snapshot feed for the IR search page. */
public final class yacysearch {
    private static final SearchExecution.Limits FEED_LIMITS = new SearchExecution.Limits(250, 10, 8, 4, 2, 4);
    private static final int FEED_BUDGET_MS = 8000;
    private static final int DOCUMENT_URL_LABEL_LENGTH = 120; // Same display limit as the classic result item.
    private static SearchSessions sessions;
    private static Switchboard owner;
    private static EmbeddedSolrConnector connector;
    private static net.yacy.cora.federate.yacy.Distribution network;
    private static Map<String, String> storedFacets = Map.of();
    private static SearchExecution execution;
    private static DisplayedResultCrawler displayedCrawler;

    public static serverObjects respond(final RequestHeader header, final serverObjects post, final serverSwitch env) throws org.json.JSONException {
        return respond(header, post, env, false);
    }

    static serverObjects respond(final RequestHeader header, final serverObjects post, final serverSwitch env, final boolean preview) throws org.json.JSONException {
        final Switchboard sb = (Switchboard) env;
        final servletProperties prop = new servletProperties();
        final ResponseHeader out = new ResponseHeader(200);
        out.put("Cache-Control", "private, no-store");
        prop.setOutgoingHeader(out);
        final boolean admin = sb.verifyAuthentication(header);
        if (!admin && (!sb.getConfigBool(SwitchboardConstants.PUBLIC_SEARCHPAGE, true) || (post != null && post.containsKey("auth")))) {
            prop.authenticationRequired();
            return prop;
        }
        final String client = header.getRemoteAddr();
        final boolean whitelist = Domains.matchesList(client, sb.networkWhitelist);
        if (!whitelist && Domains.matchesList(client, sb.networkBlacklist)) throw new TemplateProcessingException("Search access denied.", 403);
        final boolean globalAllowed = sb.peers != null &&
                (sb.getConfigBool(SwitchboardConstants.INDEX_RECEIVE_ALLOW_SEARCH, true) || (sb.isRobinsonMode()
                && SwitchboardConstants.CLUSTER_MODE_PUBLIC_CLUSTER.equals(sb.getConfig(SwitchboardConstants.CLUSTER_MODE, ""))));
        final String extension = header.get(HeaderFramework.CONNECTION_PROP_EXT, "html");
        final boolean feed = preview || "rss".equals(extension);
        if (feed) {
            final StringJoiner params = new StringJoiner("&");
            int options = 0;
            for (final String key : List.of("query", "resource", "contentdom", "strictContentDom", "lr", "collection", "indexof", "verify", "constraint", "auth")) {
                if (post == null || !post.containsKey(key)) continue;
                final String value = "auth".equals(key) ? "" : post.get(key);
                params.add(key + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
                if (preview && !"query".equals(key)) {
                    final String prefix = "options_" + options++ + "_";
                    prop.put(prefix + "key", key);
                    prop.putXML(prefix + "value", value);
                }
            }
            prop.put("options", options);
            final String suffix = params.length() == 0 ? "" : "?" + params;
            if (!preview) {
                out.put("Vary", "Accept, Sec-Fetch-Mode");
                if (HeaderFramework.METHOD_GET.equals(header.getMethod()) && "navigate".equals(header.get(HeaderFramework.SEC_FETCH_MODE, "navigate"))
                        && (post == null || (!"rss".equals(post.get("format")) && !post.containsKey("run") && !post.containsKey("displayed")))) {
                    // An explicit HTML preference opens the reading view. Generic clients receive RSS.
                    final QuotedQualityCSV accept = new QuotedQualityCSV();
                    accept.addValue(header.get(HeaderFramework.ACCEPT, ""));
                    for (final String type : accept) {
                        if ("text/html".equalsIgnoreCase(type)) {
                            prop.put(serverObjects.ACTION_LOCATION, "searchfeed.html" + suffix);
                            return prop;
                        }
                        if ("application/rss+xml".equalsIgnoreCase(type) || "application/xml".equalsIgnoreCase(type) || "text/xml".equalsIgnoreCase(type)) break;
                    }
                }
            }
            final String base = YaCyDefaultServlet.getContext(header, sb) + "/ir/";
            final String self = base + "yacysearch.rss" + suffix + (suffix.isEmpty() ? "?" : "&") + "format=rss";
            prop.putXML("self", self);
            if (preview) {
                prop.putXML("base", base + "yacysearch.html" + suffix);
                prop.putXML("searched_self", self);
            } else {
                out.put(HeaderFramework.CONTENT_TYPE, "application/rss+xml; charset=UTF-8");
                final String reading = base + "searchfeed.html" + suffix;
                prop.putXML("base", reading);
                prop.putXML("reading", reading); // Also serve already installed RSS templates.
                prop.put("feedInfo", true);
                prop.putXML("feedInfo_self", self);
            }
            if (preview && (post == null || (post.get("query", "").isBlank() && !post.containsKey("run") && !post.containsKey("displayed")))) {
                prop.put("searched", false);
                prop.put("query", "");
                return prop;
            }
        }
        if (!"json".equals(extension) && !feed) {
            final JSONObject config = new JSONObject();
            config.put("admin", admin);
            config.put("global", globalAllowed);
            config.put("topmenu", sb.getConfigBool("publicTopmenu", true));
            config.put("login", sb.getConfigBool(SwitchboardConstants.SEARCH_PUBLIC_TOP_NAV_BAR_LOGIN,
                    SwitchboardConstants.SEARCH_PUBLIC_TOP_NAV_BAR_LOGIN_DEFAULT));
            config.put("greeting", sb.getConfigBool(SwitchboardConstants.GREETING_NETWORK_NAME, false)
                    ? sb.getConfig("network.unit.description", "") : sb.getConfig(SwitchboardConstants.GREETING, ""));
            config.put("logo", sb.getConfig(SwitchboardConstants.GREETING_SMALL_IMAGE, "env/grafics/YaCyLogo2012.svg"));
            config.put("largeLogo", sb.getConfig(SwitchboardConstants.GREETING_LARGE_IMAGE, "env/grafics/YaCyLogo_120ppi.png"));
            config.put("logoAlt", sb.getConfig(SwitchboardConstants.GREETING_IMAGE_ALT, "YaCy"));
            config.put("homepage", sb.getConfig(SwitchboardConstants.GREETING_HOMEPAGE, ""));
            config.put("chat", sb.getConfigBool("ai.shield.show-chat-link", false));
            if (admin) config.put("username", sb.getConfig(SwitchboardConstants.ADMIN_ACCOUNT_USER_NAME, "admin"));
            config.put("strict", sb.getConfigBool(SwitchboardConstants.SEARCH_STRICT_CONTENT_DOM, false));
            config.put("pageSize", sb.getConfigInt("search.items", 10));
            config.put("navigation", sb.getConfig("search.navigation", "hosts,authors,namespace,topics,filetype,protocol,language,location"));
            config.put("navLimit", sb.getConfigInt("search.navigation.maxcount", 100));
            config.put("about", sb.getConfig("about.body", ""));
            config.put("aboutTitle", sb.getConfig("about.headline", ""));
            config.put("target", sb.getConfig("search.target", "_self"));
            config.put("autoRank", sb.getConfigBool(SwitchboardConstants.SEARCH_JS_RESORT, SwitchboardConstants.SEARCH_JS_RESORT_DEFAULT));
            final JSONArray domains = new JSONArray();
            for (final String domain : List.of("text","image","audio","video","app")) {
                if (sb.getConfigBool("search." + domain, true)) domains.put(domain);
            }
            config.put("domains", domains);
            final JSONObject show = new JSONObject();
            for (final String key : List.of("favicon","date","size","keywords","metadata","parser","citation","pictures","cache","proxy","indexbrowser","vocabulary","ranking")) {
                show.put(key, sb.getConfigBool("search.result.show." + key, List.of("favicon","date","citation","cache","indexbrowser").contains(key))
                        && (!"proxy".equals(key) || sb.getConfigBool("proxyURL", false)));
            }
            config.put("show", show);
            prop.putXML("settings", config.toString());
            return prop;
        }
        if (post == null) throw new TemplateProcessingException("A query or run is required.", 400);
        final SearchSessions.Session session;
        final boolean allowFeedPeers;
        final boolean polling = post.containsKey("run");
        final boolean display = post.containsKey("displayed");
        final boolean extend = post.containsKey("more");
        final long more = post.getLong("more", -1);
        if (extend && (!polling || display || feed || !"json".equals(extension) || more < 0)) {
            throw new TemplateProcessingException("Expected a JSON run and its nonnegative revision for more.", 400);
        }
        if (display && (!polling || !"json".equals(extension))) throw new TemplateProcessingException("A JSON search run is required.", 400);
        if (display && !HeaderFramework.METHOD_POST.equals(header.getMethod())) throw new TemplateProcessingException("POST required.", 405);
        final Set<String> displayed = new HashSet<>();
        if (display) {
            final String site = header.get("Sec-Fetch-Site");
            final String origin = header.get("Origin");
            if (!"1".equals(header.get("X-YaCy-Display")) || (site != null && !"same-origin".equals(site))
                    || (site == null && origin != null && !YaCyDefaultServlet.getContext(header, sb).equalsIgnoreCase(origin))) {
                throw new TemplateProcessingException("Same-origin display report required.", 403);
            }
            final String ids = post.get("displayed", "");
            if (ids.length() > 1299 || !ids.matches("[A-Za-z0-9_-]{12}(,[A-Za-z0-9_-]{12}){0,99}")) {
                throw new TemplateProcessingException("Expected 1 to 100 YaCy URL hashes.", 400);
            }
            displayed.addAll(List.of(ids.split(",")));
        }
        final DisplayedResultCrawler crawler;
        if (feed && polling) throw new TemplateProcessingException("RSS requires a query.", 400);
        synchronized (yacysearch.class) {
            final long now = System.nanoTime();
            final EmbeddedSolrConnector current = sb.index.fulltext().getDefaultEmbeddedConnector();
            final var scheme = sb.peers == null ? null : sb.peers.scheme;
            if (owner != sb || current != connector || scheme != network) {
                if (execution != null) execution.close();
                sessions = null;
                displayedCrawler = null;
                execution = null;
                owner = sb;
                connector = current;
                network = scheme;
            }
            if (sessions != null) sessions.expire(now);
            if (polling) {
                allowFeedPeers = false;
                final var cached = sessions == null ? null : sessions.get(post.get("run"), client, admin, globalAllowed);
                if (cached == null) {
                    throw new TemplateProcessingException("This search has expired. Submit the query again.", 410);
                }
                final var page = extend ? cached.run().snapshot() : null;
                if (page != null && page.revision() == more && page.hasMore()) {
                    final boolean peers = admit(sb, header, client, admin, whitelist, cached.global());
                    if (!peers && !page.moreSolr()) {
                        if (sb.peers.sizeConnected() == 0) throw new TemplateProcessingException("No peers connected for the next page.", 503);
                        throw new TemplateProcessingException("Peer search rate limit reached. Try again later.", 429);
                    }
                    try {
                        session = sessions.nextPage(cached, more, peers);
                    } catch (final RejectedExecutionException busy) {
                        throw new TemplateProcessingException("Search workers are busy. Try again shortly.", 503);
                    }
                } else session = cached;
            } else {
                if (!List.of("", "false", "off").contains(post.get("verify", "")) ||
                        !List.of("", "______").contains(post.get("constraint", ""))) {
                    throw new TemplateProcessingException("Use classic search for live verification or RWI constraints.", 400);
                }
                final String text = post.get("query", "").strip();
                if (text.isEmpty() || text.length() > 256) throw new TemplateProcessingException("Enter between 1 and 256 characters.", 400);
                final SearchQuery query;
                try {
                    final SearchQuery parsed = SearchQuery.parse(text);
                    final String domain = post.get("contentdom", "all").toLowerCase(Locale.ROOT);
                    if (!sb.getConfigBool("search." + ("all".equals(domain) ? "text" : domain), true)) {
                        throw new TemplateProcessingException("This search type is disabled on this peer.", 403);
                    }
                    final SearchQuery.Domain type = SearchQuery.Domain.valueOf(domain.toUpperCase(Locale.ROOT));
                    final String lr = post.get("lr", "").replaceFirst("^lang_", "");
                    if (!lr.isEmpty() && parsed.filters().language() != null && !lr.equalsIgnoreCase(parsed.filters().language())) {
                        throw new IllegalArgumentException("The query and language selector specify different languages.");
                    }
                    final String collection = post.get("collection", "").strip();
                    if (collection.length() > 100) throw new IllegalArgumentException("Collection name exceeds 100 characters.");
                    query = new SearchQuery(text, parsed.clauses(), new SearchQuery.Filters(parsed.filters().site(),
                            lr.isEmpty() ? parsed.filters().language() : lr, type, post.getBoolean("strictContentDom"),
                            collection.isEmpty() ? null : collection, "on".equals(post.get("indexof", "")), parsed.filters().filetype()));
                } catch (final IllegalArgumentException e) {
                    throw new TemplateProcessingException(e.getMessage(), 400);
                }
                final String resource = post.get("resource", "global");
                if (!"local".equals(resource) && !"global".equals(resource)) throw new TemplateProcessingException("Unknown search scope.", 400);
                final boolean global = globalAllowed && "global".equals(resource);
                final boolean allowPeerWork = admit(sb, header, client, admin, whitelist, global);
                if (connector == null || connector.isClosed()) throw new TemplateProcessingException("Embedded Solr is unavailable.", 503);
                sb.localSearchLastAccess = System.currentTimeMillis();
                final Map<String, String> extras = new HashMap<>();
                for (final String entry : sb.getConfig("search.navigation", "").split(",")) {
                    if (!entry.trim().startsWith("year:")) continue;
                    for (final String option : entry.trim().split(":")) {
                        try {
                            final CollectionSchema field = CollectionSchema.valueOf(option);
                            if (field.getType() == SolrType.date && field != CollectionSchema.dates_in_content_dts && field != CollectionSchema.last_modified) {
                                extras.put(field.getSolrFieldName(), "year:" + field.name());
                            }
                            break;
                        } catch (final IllegalArgumentException ignored) { /* Navigator name, label or sort option. */ }
                    }
                }
                final var omitted = sb.getConfigSet("search.result.show.vocabulary.omit");
                if (LibraryProvider.autotagging != null) for (final var vocabulary : LibraryProvider.autotagging.getVocabularies()) {
                    final String name = vocabulary.getName();
                    if (!omitted.contains(name)) {
                        extras.put(CollectionSchema.VOCABULARY_PREFIX + name + CollectionSchema.VOCABULARY_TERMS_SUFFIX, "vocabulary:" + name);
                    }
                }
                if (execution == null || !extras.equals(storedFacets)) {
                    if (execution != null) execution.close();
                    storedFacets = Map.copyOf(extras);
                    final var local = new SolrRetrieval(connector, extras);
                    execution = new SearchExecution(local, new DHTRetrieval(sb), new RemoteSolrRetrieval(sb, local),
                            new SearchExecution.Limits(100, 10, 8, 4, 2, 4), 8, 12);
                    sessions = new SearchSessions(execution);
                }
                try {
                    allowFeedPeers = feed && allowPeerWork;
                    session = feed ? sessions.search(query, client, admin, global, allowPeerWork, now, FEED_BUDGET_MS, FEED_LIMITS)
                            : sessions.search(query, client, admin, global, allowPeerWork, now);
                } catch (final RejectedExecutionException busy) {
                    throw new TemplateProcessingException("Search workers are busy. Try again shortly.", 503);
                }
            }
            if (display && session.global() && sb.getConfigBool(SwitchboardConstants.REMOTESEARCH_RESULT_STORE, true)) {
                if (displayedCrawler == null) displayedCrawler = new DisplayedResultCrawler(sb, connector);
                crawler = displayedCrawler;
            } else crawler = null;
        }
        final Set<String> excludedHosts = DigestURL.hosthashess(sb.getConfig("search.excludehosth", ""));
        if (display) {
            if (crawler != null) {
                for (final var hit : session.run().snapshot().hits()) {
                    final var doc = hit.document();
                    if (!displayed.contains(doc.urlHash()) || hit.sources().contains(SearchCandidate.Source.LOCAL_SOLR)
                            || !visible(doc, excludedHosts)) continue;
                    try {
                        final DigestURL url = new DigestURL(doc.url().toString());
                        if (doc.urlHash().equals(ASCII.String(url.hash()))) crawler.submit(url, hit.source());
                    } catch (final MalformedURLException invalid) { /* Unusable peer URL. */ }
                    catch (final IOException failure) {
                        sb.log.warn("Could not prepare displayed result for crawling: " + doc.urlHash(), failure);
                        throw new TemplateProcessingException("Could not queue the displayed result. Try again later.", 503);
                    }
                }
            }
            prop.put("payload", "{\"acknowledged\":true}");
            return prop;
        }
        final SearchExecution.Snapshot snapshot;
        try {
            if (feed && !session.run().limits().equals(FEED_LIMITS)) {
                // A subscription opened from the interactive page can join its smaller round.
                // Let that round finish, then spend the remaining budget on the shared session.
                final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FEED_BUDGET_MS);
                final var first = session.run().awaitFinal(FEED_BUDGET_MS);
                SearchExecution.Run next = session.run();
                if (allowFeedPeers || first.reports().stream().anyMatch(r -> r.stage() == SearchExecution.Stage.SOLR
                        && r.outcome() != SearchExecution.Outcome.COMPLETE)) {
                    synchronized (yacysearch.class) {
                        final var latest = sessions == null ? null : sessions.get(session.handle(), client, admin, globalAllowed);
                        final int left = (int) TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime());
                        if (latest != null && latest.run() != session.run()) next = latest.run();
                        else if (latest != null && left > 0) next = sessions.search(session.query(), client, admin,
                                session.global(), allowFeedPeers, System.nanoTime(), left, FEED_LIMITS).run();
                    }
                }
                snapshot = next == session.run() ? first : next.awaitFinal((int) Math.max(0, TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())));
            } else {
                snapshot = feed ? session.run().awaitFinal() : polling && !extend ? session.run().awaitUpdate(post.getLong("after", -1), 800) : session.run().awaitFirst(250);
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TemplateProcessingException("Search read interrupted.", 503);
        }
        if (feed) {
            prop.put("searched", true);
            searchfeed.putText(prop, "query", post.get("query", ""));
            searchfeed.putResults(prop, snapshot, excludedHosts, session.query().filters().domain() == SearchQuery.Domain.IMAGE,
                    preview, preview && ImageViewer.hasFullViewingRights(header, sb));
            return prop;
        }
        final JSONObject data = new JSONObject();
        data.put("run", session.handle()).put("revision", snapshot.revision()).put("state", snapshot.state().name());
        data.put("resource", session.global() ? "global" : "local");
        data.put("hasMore", snapshot.hasMore()).put("solrOffset", snapshot.solrOffset()).put("remainingPrimary", snapshot.remainingPrimary());
        data.put("reportDisplayed", session.global() && sb.getConfigBool(SwitchboardConstants.REMOTESEARCH_RESULT_STORE, true));
        if (polling && snapshot.state() == SearchExecution.State.RUNNING && snapshot.revision() == post.getLong("after", -1)) {
            prop.put("payload", data.put("unchanged", true).toString());
            return prop;
        }
        final boolean full = ImageViewer.hasFullViewingRights(header, sb);
        final boolean showCache = sb.getConfigBool("search.result.show.cache", true);
        data.put("positiveTerms", new JSONArray(session.query().positiveTerms()));
        final JSONArray hits = new JSONArray(), reports = new JSONArray();
        final Set<String> peerHashes = new TreeSet<>(snapshot.pendingPeers());
        final SearchQuery.Domain domain = session.query().filters().domain();
        final boolean documents = domain == SearchQuery.Domain.TEXT || domain == SearchQuery.Domain.ALL;
        for (final var hit : snapshot.hits()) {
            final var doc = hit.document();
            if (!visible(doc, excludedHosts)) continue;
            final JSONObject item = new JSONObject();
            final String url = doc.url().toString();
            item.put("id", doc.urlHash()).put("url", url).put("title", doc.title());
            if (documents && url.length() > DOCUMENT_URL_LABEL_LENGTH) {
                item.put("urlLabel", nxTools.shortenURLString(doc.url().toASCIIString(), DOCUMENT_URL_LABEL_LENGTH));
            }
            item.put("language", doc.language()).put("modified", Objects.toString(doc.modified(), "")).put("score", hit.score());
            final var ranking = hit.ranking();
            item.put("ranking", new JSONObject().put("coveredTerms", ranking.coveredTerms()).put("titleTerms", ranking.titleTerms())
                    .put("exactTitle", ranking.exactTitle()).put("extraWords", ranking.extraWords() == null ? JSONObject.NULL : ranking.extraWords())
                    .put("frequencyScore", ranking.frequencyScore()));
            item.put("snippet", doc.display().snippet()).put("mime", doc.display().mime()).put("bytes", doc.display().bytes());
            final String passage = doc.display().resultPassage();
            item.put("passage", passage.isEmpty() ? doc.metadataSummary() : passage);
            item.put("location", doc.display().coordinates()).put("facets", new JSONObject(doc.display().facets()));
            item.put("media", new JSONArray(doc.display().media()));
            if (showCache) item.put("cached", Cache.has(ASCII.getBytes(doc.urlHash())));
            if ("https".equals(doc.url().getScheme()) || "http".equals(doc.url().getScheme())) {
                if (sb.getConfigBool("search.result.show.favicon", true)) {
                    item.put("favicon", imageUrl(doc.url().resolve("/favicon.ico").toString(), true, full));
                }
                final JSONObject previews = new JSONObject();
                if (doc.display().mime().startsWith("image/")) previews.put(url, imageUrl(url, false, full));
                if (domain == SearchQuery.Domain.IMAGE) for (final String image : doc.display().media()) {
                    previews.put(image, imageUrl(image, false, full));
                }
                item.put("previews", previews);
            }
            if (admin) item.put("encodedUrl", crypt.simpleEncode(url));
            final JSONArray sources = new JSONArray();
            final Set<String> reportedSources = new HashSet<>();
            for (final var source : hit.sources()) {
                final String identity = source.peerHash() == null ? "local" : source.peerHash();
                if (reportedSources.add(identity)) sources.put(identity);
                if (source.peerHash() != null) peerHashes.add(source.peerHash());
            }
            hits.put(item.put("sources", sources));
        }
        for (final var r : snapshot.reports()) {
            reports.put(new JSONObject().put("stage", r.stage().name())
                    .put("outcome", r.outcome().name()).put("matches", r.matches()).put("exact", r.exactMatches())
                    .put("admitted", r.admitted()).put("skipped", r.skipped()).put("peer", r.peerHash()));
            if (r.peerHash() != null) peerHashes.add(r.peerHash());
        }
        final JSONObject peerNames = new JSONObject();
        final var peers = sb.peers;
        if (peers != null) for (final String hash : peerHashes) {
            final var seed = peers.getConnected(hash);
            if (seed != null) peerNames.put(hash, seed.getName());
        }
        data.put("pendingPeers", new JSONArray(snapshot.pendingPeers())).put("peerNames", peerNames);
        prop.put("payload", data.put("hits", hits).put("reports", reports).toString().replace("<", "\\u003c"));
        return prop;
    }

    /** Apply the peer's publication policy to the winning URL from either backend. */
    static boolean visible(final SearchCandidate.Document doc, final Set<String> excludedHosts) {
        if (doc.url() == null || doc.url().getUserInfo() != null ||
                !List.of("https", "http", "ftp").contains(doc.url().getScheme())) return false;
        try {
            final DigestURL url = new DigestURL(doc.url().toString(), ASCII.getBytes(doc.urlHash()));
            return (excludedHosts == null || !excludedHosts.contains(url.hosthash()))
                    && !Switchboard.urlBlacklist.isListed(BlacklistType.SEARCH, url);
        } catch (final MalformedURLException invalid) {
            return false;
        }
    }

    static String imageUrl(final String url, final boolean icon, final boolean full) {
        try {
            final DigestURL image = new DigestURL(url);
            if (image.getUserInfo() != null || (!image.isHTTP() && !image.isHTTPS())) return "";
            return (icon ? "../ViewFavicon.png?maxwidth=16&maxheight=16&isStatic=true" : "../ViewImage.png?maxwidth=640&maxheight=480")
                    + (full ? "&url=" + URLEncoder.encode(url, StandardCharsets.UTF_8) : "&code=" + URLLicense.aquireLicense(image));
        } catch (final MalformedURLException invalid) {
            return "";
        }
    }

    private static boolean admit(final Switchboard sb, final RequestHeader header, final String client,
            final boolean admin, final boolean whitelist, final boolean global) {
        boolean allowPeerWork = global && sb.peers.sizeConnected() > 0;
        if (!admin && !whitelist && !header.accessFromLocalhost() && !sb.isIntranetMode() && !sb.isAllIPMode()) {
            final TreeSet<Long> history = sb.localSearchTracker.computeIfAbsent(client, k -> new TreeSet<>());
            synchronized (history) {
                final long t = System.currentTimeMillis();
                history.headSet(t - 600_000).clear();
                if (limited(sb, history, t, false)) throw new TemplateProcessingException("Search rate limit reached. Try again later.", 429);
                allowPeerWork &= !limited(sb, history, t, true);
                long key = t;
                while (!history.add(key)) key++;
            }
            if (sb.localSearchTracker.size() > 100) {
                sb.localSearchTracker.entrySet().removeIf(entry -> {
                    final var times = entry.getValue();
                    synchronized (times) { return times.isEmpty() || times.last() < System.currentTimeMillis() - 600_000; }
                });
            }
        }
        return allowPeerWork;
    }

    private static boolean limited(final Switchboard sb, final TreeSet<Long> times, final long t, final boolean peers) {
        final SearchAccessRateConstants[] limits = peers ? new SearchAccessRateConstants[]{SearchAccessRateConstants.PUBLIC_MAX_P2P_ACCESS_3S,
                SearchAccessRateConstants.PUBLIC_MAX_P2P_ACCESS_1MN, SearchAccessRateConstants.PUBLIC_MAX_P2P_ACCESS_10MN}
                : new SearchAccessRateConstants[]{SearchAccessRateConstants.PUBLIC_MAX_ACCESS_3S, SearchAccessRateConstants.PUBLIC_MAX_ACCESS_1MN,
                        SearchAccessRateConstants.PUBLIC_MAX_ACCESS_10MN};
        final long[] windows = {3000, 60_000, 600_000};
        for (int i = 0; i < windows.length; i++) {
            if (times.tailSet(t - windows[i]).size() >= sb.getConfigInt(limits[i].getKey(), limits[i].getDefaultValue())) return true;
        }
        return false;
    }
}
