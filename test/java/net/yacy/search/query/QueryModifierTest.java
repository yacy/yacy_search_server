package net.yacy.search.query;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class QueryModifierTest {

    /**
     * Test of the author: modifier in the parse method, of class QueryModifier.
     */
    @Test
    public void testParseAuthor() {
        // Parameter: {query, expected remaining query, expected author}
        final String[][] testdata = {
                {"cats author:smith", "cats", "smith"},
                {"cats author:(john smith)", "cats", "john smith"},
                {"cats author:", "cats", null}, // nothing after the colon
                {"author:", "", null}
        };

        for (final String[] test : testdata) {
            final QueryModifier modifier = new QueryModifier(0);
            assertEquals(test[0], test[1], modifier.parse(test[0]));
            assertEquals(test[0], test[2], modifier.author);
        }
    }

}
