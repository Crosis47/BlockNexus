package com.example.blocknexus;

import org.sqlite.SQLiteConnection;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.logging.Logger;

/** Only launched in the disposable child. No shutdown, close, or finally on a crash. */
public final class TransferCrashChild {
    static final int HALT = 79;
    private static String fault;
    private static Path root;
    private static int hits;
    private static final java.util.concurrent.CountDownLatch candidateWritten = new java.util.concurrent.CountDownLatch(1);
    private static final java.util.concurrent.CountDownLatch bothCandidates = new java.util.concurrent.CountDownLatch(2);

    public static void main(String[] args) throws Exception {
        root = Path.of(args[0]);
        fault = args[1];
        if (!Files.isRegularFile(root.resolve("fixture-only"))) throw new AssertionError("missing test marker");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> save("shutdown", fault)));
        var directory = TransferOutbox.directory(root);
        if (fault.equals("MANUAL")) {
            try (var paths = Files.list(directory)) {
                String name = paths.filter(p -> p.toString().endsWith(".intent")).findFirst().orElseThrow()
                    .getFileName().toString();
                TransferRecovery.main(new String[]{root.toString(), name, "4"});
            }
        }
        try (var box = new TransferOutbox(directory)) {
            if (fault.equals("CONTENDER")) {
                try {
                    box.acquire();
                    throw new AssertionError("second writer acquired lease");
                } catch (IOException expected) {
                    if (!expected.getMessage().contains("already has a writer")) throw expected;
                    return;
                }
            }
            box.acquire();
            if (fault.equals("REPLAY") || fault.equals("RESTART")) {
                DurableTransfers.recover(box, TransferCrashChild::commit);
                if (fault.equals("RESTART")) return;
                throw new AssertionError("did not halt during replay");
            }
            var transfers = new DurableTransfers(box, Runnable::run, TransferCrashChild::commit,
                Logger.getLogger("transfer-child"));
            var bin = new NetworkedBins.Bin("builders", NexusTrackingManager.TrackingMode.PLAYER, "STONE");
            var entry = box.entry(new UUID(0, 1), bin, null, 5, 5, -1, "deposit");
            if (fault.startsWith("WORLD_")) {
                var fifo = new java.util.ArrayDeque<Runnable>();
                var staged = new DurableTransfers(box, fifo::add, TransferCrashChild::commit, Logger.getGlobal());
                var flush = new MinecraftSaves.WorldBatch();
                var receipt = staged.apply(entry, n -> n, e -> {}, () -> flush);
                if (receipt.accepted() != 5 || fifo.size() != 1 || receipt.committed().toCompletableFuture().isDone())
                    throw new AssertionError("world transfer missing or committed early");
                if (!candidateWritten.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("no world candidate");
                if (!box.unconfirmed().equals(java.util.List.of(directory.resolve(
                        "%020d-%s.intent".formatted(entry.sequence(), entry.writer())))))
                    throw new AssertionError("premature world seal");
                crash("WORLD_UNSAVED");
                save("remaining", "0");
                crash("WORLD_SAVED");
                flush.complete(null);
                crash("WORLD_READY");
                if (!fault.equals("WORLD_FULL") || hits != 1 || staged.accepting())
                    throw new AssertionError("failed world seal not fenced");
                fifo.remove().run();
                receipt.committed().toCompletableFuture().join();
                if (!staged.accepting() || hits != 2) throw new AssertionError("world retry failed");
                return;
            }
            if (fault.startsWith("STAGED_")) {
                boolean partial = fault.startsWith("STAGED_PARTIAL_");
                var fifo = new java.util.ArrayDeque<Runnable>();
                var staged = new DurableTransfers(box, fifo::add, TransferCrashChild::commit, Logger.getGlobal());
                var receipt = staged.applyInventory(entry, n -> {
                    if (fault.equals("STAGED_DENIED")) throw new AssertionError("effect without intent");
                    crash("STAGED_BEFORE_EFFECT");
                    if (partial) return 2;
                    return n;
                }, e -> {}, () -> {
                    crash("STAGED_UNSAVED");
                    save("remaining", partial ? "3" : "0");
                    crash("STAGED_PARTIAL_SAVED");
                    crash("STAGED_SAVED");
                });
                crash("STAGED_PARTIAL_READY");
                crash("STAGED_READY");
                if (fault.equals("STAGED_PARTIAL_DENIED")) {
                    if (hits != 2 || receipt.accepted() != 2 || staged.accepting() || fifo.size() != 1)
                        throw new AssertionError("failed correction not fenced");
                    fifo.remove().run();
                    if (!receipt.committed().toCompletableFuture().isCompletedExceptionally())
                        throw new AssertionError("failed correction committed");
                    return;
                }
                if (fault.equals("STAGED_DENIED")) {
                    if (!receipt.unavailableNow() || hits != 1 || !fifo.isEmpty())
                        throw new AssertionError("failed intent was admitted");
                    return;
                }
                if (!fault.equals("STAGED_FULL") || hits != 1 || staged.accepting()
                    || receipt.accepted() != 5) throw new AssertionError("staging failure not fenced");
                fifo.remove().run();
                receipt.committed().toCompletableFuture().join();
                if (!staged.accepting() || hits != 2) throw new AssertionError("staged retry failed");
                return;
            }
            crash("BEFORE_INTENT");
            var result = transfers.apply(entry, n -> {
                crash("BEFORE_EFFECT");
                save("remaining", "3");
                crash("PARTIAL");
                save("remaining", "1");
                crash("BEFORE_SEAL");
                return 4;
            }, e -> {});
            if (hits == 0) throw new AssertionError("fault missed: " + fault);
            if (fault.equals("FULL_SEAL")) {
                if (hits != 2 || transfers.accepting()) throw new AssertionError("unsealed retry not fenced");
            } else if (fault.equals("DELETE")) {
                if (!result.committed().toCompletableFuture().isCompletedExceptionally())
                    throw new AssertionError("acknowledged before cleanup");
            } else if (!result.unavailableNow()) throw new AssertionError("effect admitted");
        }
    }

    private static void save(String file, String value) {
        try {
            Files.writeString(root.resolve(file), value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void commit(TransferOutbox.Entry e) throws SQLException {
        crash("BEFORE_SQL");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("storage.db"))) {
            c.unwrap(SQLiteConnection.class).addUpdateListener((type, db, table, row) -> {
                if ("nexus_storage".equals(table)) crash("IN_SQL");
            });
            if (fault.equals("REPLAY") || fault.equals("RESTART")) TransferPersistence.replay(c, "sqlite", e);
            else TransferPersistence.commit(c, "sqlite", e);
            crash("AFTER_COMMIT");
            crash("REPLAY");
        }
    }

    private static void crash(String point) {
        if (!point.equals(fault)) return;
        save("halted", point);
        Runtime.getRuntime().halt(HALT);
    }

    // Calls inserted in a private copy of TransferOutbox.class by TransferCrashTest.
    public static void checkSync(java.nio.file.OpenOption[] options, boolean expected) {
        if (java.util.Arrays.asList(options).contains(java.nio.file.StandardOpenOption.SYNC) != expected) {
            throw new AssertionError("Unexpected outbox synchronization options: " + java.util.Arrays.toString(options));
        }
    }

    public static void boundary(Path target, String point) throws IOException {
        boolean intent = target != null && target.toString().endsWith(".intent");
        switch (point) {
            case "created" -> {
                if (intent && fault.equals("DENIED")) {
                    hits++;
                    throw new AccessDeniedException(target.toString());
                }
            }
            case "expanded" -> {
                crash(intent ? "GROW_INTENT" : "GROW_READY");
                if (intent && fault.equals("RESIZE_DENIED")) {
                    hits++;
                    throw new AccessDeniedException(target.toString());
                }
            }
            case "reset" -> crash(intent ? "RESET_INTENT" : "RESET_READY");
            case "written" -> {
                if (fault.equals("STAGED_PARTIAL_OVERLAP")) {
                    if (!intent) bothCandidates.countDown();
                    else if (++hits == 2) {
                        try {
                            if (!bothCandidates.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                throw new AssertionError("corrected candidate was not started alongside intent");
                        } catch (InterruptedException interrupted) {
                            throw new AssertionError(interrupted);
                        }
                        crash("STAGED_PARTIAL_OVERLAP");
                    }
                }
                if (intent && fault.equals("STAGED_PARTIAL_DENIED") && ++hits == 2)
                    throw new AccessDeniedException(target.toString());
                // Fail inside the cleanup scope. The "created" injection happens before
                // createTempFile returns its path to the caller.
                if (intent && fault.equals("STAGED_DENIED")) {
                    hits++;
                    throw new AccessDeniedException(target.toString());
                }
                if (fault.equals("STAGED_BEFORE_INTENT")) {
                    if (!intent) candidateWritten.countDown();
                    else {
                        try {
                            if (!candidateWritten.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                throw new AssertionError("no concurrent candidate");
                        } catch (InterruptedException interrupted) {
                            throw new AssertionError(interrupted);
                        }
                        crash("STAGED_BEFORE_INTENT");
                    }
                }
                if (!intent && fault.startsWith("WORLD_")) candidateWritten.countDown();
                if (!intent && (fault.equals("STAGED_FULL") || fault.equals("WORLD_FULL")) && ++hits == 1)
                    throw new FileSystemException(target.toString(), null, "injected staging disk full");
                crash(intent ? "IN_INTENT" : "IN_SEAL");
                if (fault.equals(intent ? "FULL_INTENT" : "FULL_SEAL")) {
                    if (++hits == 2) Thread.currentThread().interrupt(); // stop the retry loop
                    throw new FileSystemException(target.toString(), null, "injected disk full");
                }
            }
            case "forced" -> {
                crash(intent ? "SYNCED" : "SEAL_SYNCED");
                if (!intent) crash("MANUAL");
                if (intent && fault.equals("RENAME")) {
                    hits++;
                    throw new AtomicMoveNotSupportedException("temp", target.toString(), "injected");
                }
            }
            case "moved" -> crash(intent ? "RENAMED" : "SEALED");
            case "discarded" -> {
                crash("CLEANUP");
                if (fault.equals("DELETE")) {
                    hits++;
                    Thread.currentThread().interrupt();
                    throw new AccessDeniedException("injected ready deletion");
                }
            }
            default -> throw new AssertionError(point);
        }
    }
}
