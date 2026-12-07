package com.example.blocknexus;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NexusNodeLayoutTest {
    @Test
    void emptyAndSparseLayoutsReserveTheFooterInBothEditions() {
        for (boolean bedrock : List.of(false, true)) {
            var empty = NexusNodeLayout.page(List.of(), 9, bedrock);
            assertEquals(0, empty.index());
            assertEquals(bedrock ? 27 : 18, empty.inventorySize());
            assertEquals(-1, empty.slotAt(0));
            assertFalse(empty.hasPage(1));

            var sparse = NexusNodeLayout.page(List.of(500, 2, 42), 0, bedrock);
            assertEquals(empty.inventorySize(), sparse.inventorySize());
            assertEquals(List.of(2, 42, 500), sparse.slots());
            assertEquals(500, sparse.slotAt(2));
            assertEquals(-1, sparse.slotAt(-1));
            assertEquals(-1, sparse.slotAt(3));
            assertEquals(-1, sparse.slotAt(sparse.footerStart()));
        }
    }

    @Test
    void pagesUseVisibleCountAndNeverRenumberLogicalSlots() {
        var slots = IntStream.range(0, 91).map(slot -> slot * 3).boxed().toList();
        for (boolean bedrock : List.of(false, true)) {
            for (int index = 0; index < 2; index++) {
                var page = NexusNodeLayout.page(slots, index, bedrock);
                assertEquals(54, page.inventorySize());
                assertEquals(45, page.footerStart());
                assertEquals(slots.subList(index * 45, (index + 1) * 45), page.slots());
                assertTrue(page.hasPage(index + 1));
                assertEquals(-1, page.slotAt(45));
            }
            var last = NexusNodeLayout.page(slots, Integer.MAX_VALUE, bedrock);
            assertEquals(2, last.index());
            assertEquals(3, last.pageCount());
            assertEquals(270, last.slotAt(0));
            assertEquals(bedrock ? 27 : 18, last.inventorySize());
            assertFalse(last.hasPage(3));
        }
    }
}
