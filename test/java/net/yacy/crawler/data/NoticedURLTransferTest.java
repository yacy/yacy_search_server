package net.yacy.crawler.data;

import static net.yacy.crawler.data.NoticedURL.StackType.GLOBAL;
import static net.yacy.crawler.data.NoticedURL.StackType.LOCAL;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.io.File;
import java.util.Date;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.yacy.cora.document.id.DigestURL;
import net.yacy.crawler.CrawlSwitchboard;
import net.yacy.crawler.HostBalancer;
import net.yacy.crawler.retrieval.Request;
import net.yacy.crawler.robots.RobotsTxt;
import net.yacy.data.WorkTables;

public class NoticedURLTransferTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private WorkTables tables;
    private RobotsTxt robots;
    private NoticedURL queues;
    private Request request;
    private File queueDir;

    @Before
    public void setUp() throws Exception {
        this.tables = new WorkTables(this.tmp.newFolder());
        this.robots = new RobotsTxt(this.tables, null, 1);
        this.request = new Request(null, new DigestURL("http://127.0.0.1/transfer"), null,
                "pending", new Date(), "testProfile1", 3, 0);
        this.queueDir = this.tmp.newFolder();
        this.queues = new NoticedURL(this.queueDir, 100, false) {
            // Isolate scheduling: a pop removes the request but leaves its shared depth entry.
            @Override
            public Request pop(final StackType stack, final boolean delay, final CrawlSwitchboard cs, final RobotsTxt robots) {
                assertEquals(GLOBAL, stack);
                return NoticedURLTransferTest.this.request;
            }
        };
    }

    @After
    public void tearDown() {
        if (this.queues != null) this.queues.close();
        if (this.robots != null) this.robots.close();
        if (this.tables != null) this.tables.close();
    }

    @Test
    public void freshTransferPreservesDepthAndOrdinaryDuplicateChecks() throws Exception {
        final byte[] hash = this.request.url().hash();
        HostBalancer.depthCache.put(hash, this.request.depth());
        this.queues.shift(GLOBAL, LOCAL, null, this.robots);
        assertEquals(1, this.queues.stackSize(LOCAL));
        assertEquals(3, this.queues.get(hash).depth());
        assertEquals(this.request.profileHandle(), this.queues.get(hash).profileHandle());
        assertEquals(3, HostBalancer.depthCache.get(hash));
        assertNotNull(this.queues.push(GLOBAL, this.request, null, this.robots));
        assertEquals(0, this.queues.stackSize(GLOBAL));
    }

    @Test
    public void transferAlsoWorksWithColdCache() {
        this.queues.shift(GLOBAL, LOCAL, null, this.robots);
        assertEquals(1, this.queues.stackSize(LOCAL));
        assertNotNull(this.queues.get(this.request.url().hash()));
    }

    @Test
    public void realDestinationDuplicateKeepsOriginalRequest() {
        final Request original = new Request(null, this.request.url(), null, "original", new Date(), "testProfile1", 1, 0);
        assertNull(this.queues.push(LOCAL, original, null, this.robots));
        this.queues.shift(GLOBAL, LOCAL, null, this.robots);
        assertEquals(1, this.queues.stackSize(LOCAL));
        assertEquals(0, this.queues.stackSize(GLOBAL));
        assertEquals(1, this.queues.get(original.url().hash()).depth());
        assertEquals(1, HostBalancer.depthCache.get(original.url().hash()));
    }

    @Test
    public void refusedDestinationRestoresSource() throws Exception {
        // A file in place of the empty target directory also works when tests run as root.
        final File local = new File(this.queueDir, "CrawlerCoreStacks");
        java.nio.file.Files.deleteIfExists(local.toPath());
        java.nio.file.Files.createFile(local.toPath());
        HostBalancer.depthCache.put(this.request.url().hash(), this.request.depth());
        this.queues.shift(GLOBAL, LOCAL, null, this.robots);
        assertEquals(0, this.queues.stackSize(LOCAL));
        assertEquals(1, this.queues.stackSize(GLOBAL));
        assertEquals(3, this.queues.get(this.request.url().hash()).depth());
    }
}
