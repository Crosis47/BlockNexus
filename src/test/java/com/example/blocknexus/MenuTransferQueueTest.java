package com.example.blocknexus;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MenuTransferQueueTest {
    private final MenuTransferQueue queue = new MenuTransferQueue();
    private final Runnable first = () -> fail("Queue should only return the callback");
    private final Runnable second = () -> fail("Queue should only return the callback");

    @Test void sharedBudgetAndFifoPreventNewArrivalsJumpingTheQueue() {
        assertTrue(queue.immediate(1, 2));
        assertTrue(queue.immediate(1, 2));
        assertFalse(queue.immediate(1, 2));
        UUID owner = UUID.randomUUID();
        assertTrue(queue.enqueue(owner, 1, 2, first));
        assertFalse(queue.enqueue(owner, 1, 2, second));
        assertTrue(queue.enqueue(UUID.randomUUID(), 1, 2, second));
        assertNull(queue.poll(1, 2));
        assertFalse(queue.immediate(2, 2));
        assertSame(first, queue.poll(2, 2));
        assertSame(second, queue.poll(2, 2));
        assertFalse(queue.immediate(2, 2));
        assertTrue(queue.immediate(3, 2));
    }

    @Test void capacityExpiryAndCancellationNeverRunOldActions() {
        UUID owner = UUID.randomUUID();
        assertTrue(queue.enqueue(owner, 4, 1, first));
        for (int i = 1; i < 10; i++) assertTrue(queue.enqueue(UUID.randomUUID(), 4, 1, second));
        assertFalse(queue.enqueue(UUID.randomUUID(), 4, 1, first));
        queue.cancel(owner);
        assertSame(second, queue.poll(14, 1));
        assertNull(queue.poll(15, 1));
        assertFalse(queue.pending());
        assertTrue(queue.enqueue(owner, 15, 1, first));
        queue.clear();
        assertNull(queue.poll(16, 1));
    }

    @Test void elapsedWindowCoversBothQueuedAndImmediateStartsWithoutInterruptingWork() {
        var nanos = new java.util.concurrent.atomic.AtomicLong();
        var paced = new MenuTransferQueue(nanos::get);
        paced.setBudgetMillis(18);
        assertTrue(paced.immediate(40, 3));
        nanos.set(17_999_999);
        assertTrue(paced.immediate(40, 3));
        nanos.incrementAndGet();
        assertFalse(paced.immediate(40, 3));
        assertTrue(paced.enqueue(UUID.randomUUID(), 40, 3, first));
        assertTrue(paced.enqueue(UUID.randomUUID(), 40, 3, second));
        nanos.addAndGet(90_000_000);
        assertSame(first, paced.poll(41, 3));
        nanos.addAndGet(50_000_000);
        assertNull(paced.poll(41, 3));
        assertSame(second, paced.poll(42, 3));
        nanos.addAndGet(18_000_000);
        assertFalse(paced.immediate(42, 3));
        paced.setBudgetMillis(0);
        assertTrue(paced.immediate(42, 3));
        assertTrue(paced.immediate(42, 3));
        assertFalse(paced.immediate(42, 3));
    }

    @Test void refusalNoticeIsPerPlayerAndResetsWhenMenuCloses() {
        var owner = UUID.randomUUID();
        assertTrue(queue.enqueue(owner, 1, 2, first));
        assertTrue(queue.waiting(owner));
        assertTrue(queue.shouldNotify(owner, 1));
        assertFalse(queue.shouldNotify(owner, 20));
        assertTrue(queue.shouldNotify(UUID.randomUUID(), 20));
        assertTrue(queue.shouldNotify(owner, 21));
        queue.cancel(owner);
        assertFalse(queue.waiting(owner));
        assertTrue(queue.shouldNotify(owner, 21));
    }

    @Test void disabledBudgetAndTickRollover() {
        for (int i = 0; i < 100; i++) assertTrue(queue.immediate(7, 0));
        assertTrue(queue.immediate(Integer.MAX_VALUE, 1));
        assertTrue(queue.enqueue(UUID.randomUUID(), Integer.MAX_VALUE, 1, first));
        assertSame(first, queue.poll(Integer.MIN_VALUE, 1));
        assertFalse(queue.immediate(Integer.MIN_VALUE, 1));
    }
}
