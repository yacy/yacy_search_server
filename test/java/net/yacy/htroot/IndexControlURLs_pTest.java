package net.yacy.htroot;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import net.yacy.cora.federate.solr.instance.EmbeddedInstance;
import net.yacy.search.schema.CollectionSchema;
import net.yacy.search.schema.WebgraphSchema;
import net.yacy.server.serverObjects;

public class IndexControlURLs_pTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void missingLocalIndexIsNotPermissionToOptimize() {
        final serverObjects prop = new serverObjects();
        assertFalse(IndexControlURLs_p.checkOptimizeSpace(null, false, 0, prop));
        assertEquals("2", prop.get("dumprestore_optimizeStatus"));
    }

    @Test
    public void checkBothLocalCoresWithoutFillingTheDisk() throws IOException {
        final EmbeddedInstance local = new EmbeddedInstance(new File("defaults/solr"),
                temp.newFolder().getAbsoluteFile(), CollectionSchema.CORE_NAME,
                new String[] { CollectionSchema.CORE_NAME, WebgraphSchema.CORE_NAME });
        try {
            assertTrue(IndexControlURLs_p.checkOptimizeSpace(local, true, 0, new serverObjects()));
            final long reserve = Long.MAX_VALUE / 2;
            final serverObjects collection = new serverObjects();
            assertFalse(IndexControlURLs_p.checkOptimizeSpace(local, false, reserve, collection));
            assertEquals("3", collection.get("dumprestore_optimizeStatus"));
            final long required = collection.getLong("dumprestore_optimizeStatus_required", 0);
            assertTrue(required > reserve);
            assertTrue(collection.getLong("dumprestore_optimizeStatus_available", -1) >= 0);

            final serverObjects both = new serverObjects();
            assertFalse(IndexControlURLs_p.checkOptimizeSpace(local, true, reserve, both));
            assertEquals("3", both.get("dumprestore_optimizeStatus"));
            assertTrue(both.getLong("dumprestore_optimizeStatus_required", 0) > required);

            final serverObjects overflow = new serverObjects();
            assertFalse(IndexControlURLs_p.checkOptimizeSpace(local, false, Long.MAX_VALUE, overflow));
            assertEquals("2", overflow.get("dumprestore_optimizeStatus"));
        } finally {
            local.close();
        }
    }
}
