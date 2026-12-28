package com.example.blocknexus;

import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

final class DurableTransfers {
    enum Status { UNCHANGED, UNAVAILABLE, RECOVERABLE_PENDING }

    record Result(int accepted, Status status, CompletionStage<Void> committed) {
        static Result unchanged() {
            return new Result(0, Status.UNCHANGED, CompletableFuture.completedFuture(null));
        }

        static Result unavailable() {
            return new Result(0, Status.UNAVAILABLE, CompletableFuture.failedFuture(
                new IllegalStateException("Nexus transfers are unavailable")));
        }

        boolean unavailableNow() {
            return status == Status.UNAVAILABLE;
        }
    }

    record Observation(TransferOutbox.Entry plan, CompletableFuture<Write> outcome, CompletableFuture<Void> committed) {}

    private record Write(TransferOutbox.Entry entry, boolean sealed) {}

    @FunctionalInterface
    interface Committer {
        void commit(TransferOutbox.Entry entry) throws SQLException;
    }

    private final TransferOutbox outbox;
    private final Executor writer;
    private final Committer committer;
    private final Logger logger;
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicInteger unsealed = new AtomicInteger();
    private boolean ambiguous;
    // Set only by the FIFO writer, at the failed operation's position. Earlier work must still drain.
    private volatile boolean replayRequired;
    private boolean applying;

    DurableTransfers(TransferOutbox outbox, Executor writer, Committer committer, Logger logger) {
        this.outbox = outbox;
        this.writer = writer;
        this.committer = committer;
        this.logger = logger;
    }

    boolean hasPending() {
        return pending.get() != 0 || !accepting();
    }

    boolean accepting() {
        return !ambiguous && !applying && !replayRequired && unsealed.get() == 0;
    }

    // Network transactions share our cursor but do not pass through drain().
    boolean requiresReplay() {
        return replayRequired;
    }

    Result apply(TransferOutbox.Entry plan, IntUnaryOperator effect, Consumer<TransferOutbox.Entry> publish) {
        return apply(plan, effect, publish, null);
    }

    Result apply(TransferOutbox.Entry plan, IntUnaryOperator effect, Consumer<TransferOutbox.Entry> publish,
                 Supplier<CompletableFuture<Void>> save) {
        return apply(plan, effect, publish, save, null);
    }

    Result applyInventory(TransferOutbox.Entry plan, IntUnaryOperator effect, Consumer<TransferOutbox.Entry> publish,
                          Runnable inventorySave) {
        if (!accepting()) return Result.unavailable();
        var checkpoint = outbox.inventorySave(inventorySave);
        try {
            return apply(plan, effect, publish, null, checkpoint);
        } finally {
            try {
                checkpoint.close();
            } catch (IOException failure) {
                logger.log(Level.WARNING, "Could not remove an unused Nexus transfer temporary file.", failure);
            }
        }
    }

    private Result apply(TransferOutbox.Entry plan, IntUnaryOperator effect, Consumer<TransferOutbox.Entry> publish,
                         Supplier<CompletableFuture<Void>> save, TransferOutbox.InventorySave inventorySave) {
        if (!accepting()) return Result.unavailable();
        try {
            if (inventorySave == null) outbox.prepare(plan);
            else inventorySave.prepare(plan);
        } catch (IOException e) {
            logger.log(Level.WARNING, "Could not record the Nexus transfer. The inventory effect was skipped.", e);
            return Result.unavailable();
        }

        TransferOutbox.Entry actual;
        applying = true;
        try {
            int requested = Math.abs(plan.change());
            int delivered = effect.applyAsInt(requested);
            if (delivered < 0 || delivered > requested) throw new IllegalStateException("Invalid delivered amount");
            actual = plan.withEffect(delivered);
        } catch (RuntimeException e) {
            ambiguous = true;
            logger.log(Level.SEVERE, "Unconfirmed Nexus inventory effect " + plan.sequence() + " for "
                + plan.player() + " (" + plan.context() + "). Further transfers are suspended.", e);
            return Result.unavailable();
        } finally {
            applying = false;
        }

        if ((save == null && inventorySave == null) || actual.change() == 0) return queue(actual, true, publish);
        return checkpoint(enqueueObservation(plan), actual, publish, save, inventorySave);
    }

    Result record(TransferOutbox.Entry entry, Consumer<TransferOutbox.Entry> publish) {
        return accepting() ? queue(entry, false, publish) : Result.unavailable();
    }

    Observation observe(TransferOutbox.Entry plan) {
        if (!accepting()) return null;
        try {
            outbox.prepare(plan);
        } catch (IOException failure) {
            logger.log(Level.WARNING, "Could not reserve the Nexus inventory effect (" + plan.context() + ").", failure);
            return null;
        }
        return enqueueObservation(plan);
    }

    private Observation enqueueObservation(TransferOutbox.Entry plan) {
        var observation = new Observation(plan, new CompletableFuture<>(), new CompletableFuture<>());
        pending.incrementAndGet();
        writer.execute(() -> dispatchObservation(observation));
        return observation;
    }

    Result finish(Observation observation, int used, Consumer<TransferOutbox.Entry> publish) {
        return finish(observation, used, publish, null);
    }

    Result finish(Observation observation, int used, Consumer<TransferOutbox.Entry> publish,
                  Supplier<CompletableFuture<Void>> save) {
        if (observation.outcome().isDone()) throw new IllegalStateException("Nexus use was already settled");
        if (used == 0) {
            try {
                outbox.discardIntent(observation.plan());
                observation.outcome().complete(new Write(null, true));
                return Result.unchanged();
            } catch (IOException failure) {
                // Also settle a no-op through the writer if deleting the intent cannot be confirmed.
                logger.log(Level.WARNING, "Could not clear the unused Nexus inventory reservation.", failure);
            }
        }
        TransferOutbox.Entry actual = observation.plan().withEffect(used);
        if (save != null && used != 0) return checkpoint(observation, actual, publish, save, null);
        boolean sealed = sealAfterEffect(actual);
        observation.outcome().complete(new Write(actual, sealed));
        publish.accept(actual);
        return new Result(used, Status.RECOVERABLE_PENDING, observation.committed().minimalCompletionStage());
    }

    // Keep the FIFO position and the unsealed intent until Minecraft has saved the effect.
    // The save and its completion callback both run on the server thread.
    private Result checkpoint(Observation observation, TransferOutbox.Entry actual,
                              Consumer<TransferOutbox.Entry> publish, Supplier<CompletableFuture<Void>> save,
                              TransferOutbox.InventorySave inventorySave) {
        applying = true;
        try {
            if (actual.change() != observation.plan().change()) {
                if (inventorySave == null) outbox.prepare(actual);
                else inventorySave.prepare(actual);
            }
            if (inventorySave != null) {
                observation.outcome().complete(new Write(actual, sealAfterEffect(() -> inventorySave.seal(actual))));
            } else {
                var saved = save.get();
                var candidate = saved instanceof MinecraftSaves.WorldBatch && !saved.isDone()
                    ? outbox.new WorldCandidate(actual) : null;
                saved.whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        try {
                            if (candidate != null) candidate.discard(failure);
                        } finally {
                            saveFailed(observation, failure);
                        }
                    } else {
                        try {
                            boolean sealed = candidate == null ? sealAfterEffect(actual) : sealAfterEffect(candidate::publish);
                            observation.outcome().complete(new Write(actual, sealed));
                        } catch (RuntimeException unexpected) {
                            // A callback exception must not leave the FIFO writer waiting forever.
                            saveFailed(observation, unexpected);
                        }
                    }
                });
            }
        } catch (IOException | RuntimeException failure) {
            saveFailed(observation, failure);
        } finally {
            applying = false;
        }
        // The items already moved. Never tell a caller to repeat that effect on a save failure.
        publish.accept(actual);
        return new Result(Math.abs(actual.change()), Status.RECOVERABLE_PENDING,
            observation.committed().minimalCompletionStage());
    }

    private void saveFailed(Observation observation, Throwable failure) {
        logger.log(Level.SEVERE, "Minecraft save failed for Nexus transfer " + observation.plan().sequence(), failure);
        leaveUnconfirmed(observation);
    }

    void leaveUnconfirmed(Observation observation) {
        var plan = observation.plan();
        ambiguous = true;
        observation.outcome().completeExceptionally(new IllegalStateException("Nexus inventory effect could not be confirmed"));
        logger.severe("Unconfirmed Nexus inventory effect " + plan.sequence() + " for " + plan.player()
            + " (" + plan.context() + "). Further transfers are suspended pending reconciliation.");
    }

    private void dispatchObservation(Observation observation) {
        try {
            Write write = observation.outcome().get();
            if (write.entry() != null) {
                drain(write.entry(), write.sealed(), observation.committed());
            } else {
                pending.decrementAndGet();
                observation.committed().complete(null);
            }
        } catch (InterruptedException interrupted) {
            replayRequired = true;
            pending.decrementAndGet();
            observation.committed().completeExceptionally(interrupted);
            Thread.currentThread().interrupt();
        } catch (ExecutionException failure) {
            replayRequired = true;
            pending.decrementAndGet();
            observation.committed().completeExceptionally(failure.getCause());
        }
    }

    private Result queue(TransferOutbox.Entry actual, boolean hasIntent, Consumer<TransferOutbox.Entry> publish) {
        boolean sealed;
        if (hasIntent) {
            sealed = sealAfterEffect(actual);
        } else {
            try {
                outbox.seal(actual);
                sealed = true;
            } catch (IOException failure) {
                logger.log(Level.WARNING, "Could not record the Nexus ledger update.", failure);
                return Result.unavailable();
            }
        }
        var committed = new CompletableFuture<Void>();
        pending.incrementAndGet();
        writer.execute(() -> drain(actual, sealed, committed));
        publish.accept(actual);
        return new Result(Math.abs(actual.change()), Status.RECOVERABLE_PENDING, committed.minimalCompletionStage());
    }

    private boolean sealAfterEffect(TransferOutbox.Entry actual) {
        return sealAfterEffect(() -> outbox.seal(actual));
    }

    @FunctionalInterface
    private interface Seal {
        void publish() throws IOException;
    }

    private boolean sealAfterEffect(Seal seal) {
        try {
            seal.publish();
            return true;
        } catch (IOException failure) {
            unsealed.incrementAndGet();
            logger.log(Level.SEVERE, "Could not seal the Nexus transfer. Its intent remains in the outbox.", failure);
            return false;
        }
    }

    private void drain(TransferOutbox.Entry entry, boolean sealed, CompletableFuture<Void> committed) {
        boolean logged = false;
        boolean acknowledged = false;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (!sealed) {
                        outbox.seal(entry);
                        sealed = true;
                        unsealed.decrementAndGet();
                    }
                    // Even behind a gap, finish sealing the actual quantity for offline replay.
                    if (replayRequired) return;
                    committer.commit(entry);
                    outbox.acknowledge(entry);
                    acknowledged = true;
                    committed.complete(null);
                    return;
                } catch (SQLException | IOException failure) {
                    if (!logged) {
                        logger.log(Level.WARNING, "Nexus transfer " + entry.sequence() + " for " + entry.player()
                            + " remains in the outbox. The ordered writer will retry.", failure);
                        logged = true;
                    }
                }
                Thread.sleep(1_000);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (!acknowledged) replayRequired = true;
            pending.decrementAndGet();
            if (!acknowledged) committed.completeExceptionally(
                new IllegalStateException("Nexus transfer " + entry.sequence() + " remains in the outbox for recovery"));
        }
    }

    static void recover(TransferOutbox outbox, Committer committer) throws IOException, SQLException {
        recover(outbox, batch -> {}, committer);
    }

    @FunctionalInterface
    interface BatchCheck {
        void verify(java.util.List<TransferOutbox.Entry> batch) throws SQLException;
    }

    static void recover(TransferOutbox outbox, BatchCheck check, Committer committer) throws IOException, SQLException {
        // Validate the whole batch before the first SQL claim or evidence deletion.
        var verified = new java.util.ArrayList<TransferOutbox.Entry>();
        for (var file : outbox.ready()) verified.add(outbox.read(file));
        check.verify(verified);
        for (var transfer : verified) {
            committer.commit(transfer);
            outbox.acknowledge(transfer);
        }
    }
}
