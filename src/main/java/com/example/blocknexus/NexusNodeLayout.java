package com.example.blocknexus;

import java.util.Collection;
import java.util.List;
import java.util.stream.IntStream;

final class NexusNodeLayout {
    static final int ROW_SIZE = 9;
    private static final int PAGE_SIZE = 5 * ROW_SIZE;

    private NexusNodeLayout() {}

    static List<Integer> unlockedSlots(int count) {
        return IntStream.range(0, count).boxed().toList();
    }

    static Page page(Collection<Integer> visibleSlots, int requestedPage, boolean bedrock) {
        List<Integer> slots = visibleSlots.stream().sorted().toList();
        int lastPage = Math.max(0, slots.size() - 1) / PAGE_SIZE;
        int page = Math.clamp(requestedPage, 0, lastPage);
        int start = page * PAGE_SIZE;
        return new Page(slots.subList(start, start + Math.min(PAGE_SIZE, slots.size() - start)),
            page, lastPage + 1, bedrock);
    }

    record Page(List<Integer> slots, int index, int pageCount, boolean bedrock) {
        int nodeRowsSize() {
            return Math.max(1, Math.ceilDiv(slots.size(), ROW_SIZE)) * ROW_SIZE;
        }

        int inventorySize() {
            return bedrock ? BedrockNexusView.inventorySize(nodeRowsSize()) : nodeRowsSize() + ROW_SIZE;
        }

        int footerStart() {
            return inventorySize() - ROW_SIZE;
        }

        int slotAt(int cell) {
            return cell >= 0 && cell < slots.size() ? slots.get(cell) : -1;
        }

        boolean hasPage(int page) {
            return page >= 0 && page < pageCount;
        }
    }
}
