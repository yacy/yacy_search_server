/**
 *  DisplayedResultCrawler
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
import java.util.concurrent.TimeUnit;

import net.yacy.cora.document.encoding.ASCII;
import net.yacy.cora.document.id.DigestURL;
import net.yacy.cora.federate.solr.connector.EmbeddedSolrConnector;
import net.yacy.cora.storage.HashARC;
import net.yacy.crawler.data.Cache;
import net.yacy.crawler.data.ResultURLs;
import net.yacy.crawler.data.ResultURLs.EventOrigin;
import net.yacy.crawler.retrieval.Request;
import net.yacy.search.Switchboard;
import net.yacy.search.SwitchboardConstants;

/** Submit the URL of a displayed peer hit to the ordinary local crawl and indexing pipeline. */
public final class DisplayedResultCrawler {
    private final Switchboard sb;
    private final EmbeddedSolrConnector index;
    // Cover concurrent tabs and the gap between leaving the crawl queue and becoming visible in Solr.
    private final HashARC<String, Long> recent = new HashARC<>(32_000);

    public DisplayedResultCrawler(final Switchboard sb, final EmbeddedSolrConnector index) {
        this.sb = sb;
        this.index = index;
    }

    public void submit(final DigestURL url, final SearchCandidate.Source source) throws IOException {
        if (source.backend() != SearchCandidate.Backend.REMOTE_DHT
                || (!url.isHTTP() && !url.isHTTPS()) || url.getUserInfo() != null
                || !this.sb.getConfigBool(SwitchboardConstants.REMOTESEARCH_RESULT_STORE, true)) return;
        final byte[] urlHash = url.hash();
        final String hash = ASCII.String(urlHash);
        final long now = System.nanoTime();
        synchronized (this.recent) {
            final Long previous = this.recent.get(hash);
            if (previous != null && now - previous < TimeUnit.MINUTES.toNanos(10)) return;
            this.recent.put(hash, now);
        }
        try {
            if (this.index.exists(hash)) return;
            // switchNetwork() replaces the index, profile store and stacker under this same lock.
            synchronized (this.sb) {
                if (this.sb.index.fulltext().getDefaultEmbeddedConnector() != this.index
                        || this.sb.crawlQueues.getURL(urlHash) != null) return;
                // The built-in global text snippet profile accepts cached content. Discard an older
                // copy of this URL so the crawler can acquire the page again under that same profile.
                final Request request = this.sb.loader.request(url, true, true);
                if (Cache.has(urlHash)) Cache.delete(urlHash);
                this.sb.crawlStacker.enqueueEntry(request);
                // Same provenance as Protocol's remote search: local requester, responding peer.
                ResultURLs.stack(hash, url.getHost(), request.initiator(), ASCII.getBytes(source.peerHash()), EventOrigin.QUERIES);
            }
        } catch (final IOException | RuntimeException failure) {
            synchronized (this.recent) { this.recent.remove(hash); }
            throw failure;
        }
    }
}
