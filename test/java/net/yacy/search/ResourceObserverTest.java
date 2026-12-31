package net.yacy.search;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import net.yacy.search.ResourceObserver.Space;

public class ResourceObserverTest {
    @Test
    public void noSpaceIsNeitherRecoveryNorPermissionToDelete() {
        assertEquals(Space.UNAVAILABLE, Space.forFreeBytes(0, 2, 4));
        assertEquals(Space.UNAVAILABLE, Space.forFreeBytes(0, 0, 0));
        assertEquals(Space.UNAVAILABLE, Space.forFreeBytes(-1, 2, 4));
    }

    @Test
    public void positiveReadingsRespectBothThresholds() {
        final long hard = 2L << 30;
        final long steady = 4L << 30;
        assertEquals(Space.EXHAUSTED, Space.forFreeBytes(1, hard, steady));
        assertEquals(Space.EXHAUSTED, Space.forFreeBytes(hard - 1, hard, steady));
        assertEquals(Space.NOMINAL, Space.forFreeBytes(hard, hard, steady));
        assertEquals(Space.NOMINAL, Space.forFreeBytes(steady - 1, hard, steady));
        assertEquals(Space.AMPLE, Space.forFreeBytes(steady, hard, steady));
        assertEquals(Space.AMPLE, Space.forFreeBytes(Long.MAX_VALUE, hard, steady));
    }
}
