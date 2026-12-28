package com.example.blocknexus;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static com.example.blocknexus.TransferLab.*;
import static org.junit.jupiter.api.Assertions.*;

class TransferCrashTest {
    boolean alternateSync() {
        return false;
    }

    @TempDir Path root;

    @BeforeEach void prepare() throws Exception {
        Files.createFile(root.resolve("fixture-only"));
        Files.writeString(root.resolve("remaining"), "5");
        try (var boot = new TransferLab(root)) {
            boot.recover();
        }
        instrumentOutbox();
    }

    // moved, intents, ready, committed before the next boot. A dead child cannot run normal cleanup.
    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "WORLD_UNSAVED,0,1,0,0", "WORLD_SAVED,5,1,0,0", "WORLD_READY,5,1,1,0",
        "STAGED_BEFORE_EFFECT,0,1,0,0", "STAGED_UNSAVED,0,1,0,0",
        "STAGED_SAVED,5,1,0,0", "STAGED_READY,5,1,1,0",
        "BEFORE_INTENT,0,0,0,0", "IN_INTENT,0,0,0,0", "SYNCED,0,0,0,0",
        "RENAMED,0,1,0,0", "BEFORE_EFFECT,0,1,0,0", "PARTIAL,2,1,0,0",
        "BEFORE_SEAL,4,1,0,0", "IN_SEAL,4,1,0,0", "SEAL_SYNCED,4,1,0,0",
        "SEALED,4,1,1,0", "BEFORE_SQL,4,1,1,0", "IN_SQL,4,1,1,0",
        "AFTER_COMMIT,4,1,1,4", "CLEANUP,4,0,1,4"
    })
    void abruptStop(String point, int moved, int intents, int ready, int committed) throws Exception {
        child(point, true);
        inspectAndRecover(moved, intents, ready, committed);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"FULL_INTENT,0,0,0,0", "DENIED,0,0,0,0", "RENAME,0,0,0,0",
        "WORLD_FULL,5,0,0,5",
        "FULL_SEAL,4,1,0,0", "DELETE,4,0,1,4", "STAGED_FULL,5,0,0,5"})
    void ioFailure(String point, int moved, int intents, int ready, int committed) throws Exception {
        child(point, false);
        inspectAndRecover(moved, intents, ready, committed);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"GROW_INTENT,0,0,4096", "RESET_INTENT,0,0,0",
        "GROW_READY,4,1,4096", "RESET_READY,4,1,0", "RESIZE_DENIED,0,0,-1"})
    void ntfsScratchFailure(String point, int moved, int intents, int scratchLength) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(!alternateSync() && File.separatorChar == '\\'
            && "NTFS".equalsIgnoreCase(Files.getFileStore(root).type()), "Windows NTFS write-through only");
        child(point, scratchLength >= 0);
        try (var boot = new TransferLab(root)) {
            var scratch = boot.files(".tmp");
            if (scratchLength < 0) assertTrue(scratch.isEmpty());
            else {
                assertEquals(1, scratch.size());
                assertEquals(scratchLength, Files.size(scratch.getFirst()));
            }
        }
        inspectAndRecover(moved, intents, 0, 0);
    }

    @Test void unpublishedCandidateCannotAuthorizeAnEffectOrReplay() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("Linux".equals(System.getProperty("os.name")));
        child("STAGED_BEFORE_INTENT", true);
        try (var boot = new TransferLab(root)) {
            assertEquals(2, boot.files(".tmp").size());
        }
        inspectAndRecover(0, 0, 0, 0);
    }

    @Test void correctedCandidateOverlapsReplacementWithoutAuthorizingReplay() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("Linux".equals(System.getProperty("os.name")));
        child("STAGED_PARTIAL_OVERLAP", true);
        try (var boot = new TransferLab(root)) {
            assertEquals(3, boot.files(".tmp").size());
        }
        inspectAndRecover(0, 1, 0, 0);
    }

    @Test void failedCorrectionDiscardsBothCandidatesAndFencesWriter() throws Exception {
        child("STAGED_PARTIAL_DENIED", false);
        try (var boot = new TransferLab(root)) {
            assertTrue(boot.files(".tmp").isEmpty());
        }
        inspectAndRecover(0, 1, 0, 0);
    }

    @Test void interruptedPartialSaveRequiresReviewOfCorrectedQuantity() throws Exception {
        child("STAGED_PARTIAL_SAVED", true);
        String name;
        try (var boot = new TransferLab(root)) {
            assertTrue(boot.files(".ready").isEmpty());
            assertThrows(IOException.class, boot::recover);
            var path = boot.box.unconfirmed().getFirst();
            assertEquals(2, boot.box.read(path).change());
            name = path.getFileName().toString();
            assertLedger(boot, 0);
        }
        assertThrows(IOException.class, () -> resolve(root, name, 5));
        resolve(root, name, 2);
        inspectAndRecover(2, 1, 1, 0);
    }

    @Test void onlyCorrectedQuantityReplaysAfterCrash() throws Exception {
        child("STAGED_PARTIAL_READY", true);
        inspectAndRecover(2, 1, 1, 0);
    }

    @Test void rejectedIntentDiscardsAnySpeculativeWrite() throws Exception {
        child("STAGED_DENIED", false);
        try (var boot = new TransferLab(root)) {
            assertTrue(boot.files(".tmp").isEmpty());
        }
        inspectAndRecover(0, 0, 0, 0);
    }

    @Test void interruptedReconciliationThenInterruptedReplay() throws Exception {
        child("BEFORE_SEAL", true);
        child("MANUAL", true);
        String name;
        try (var boot = new TransferLab(root)) {
            assertThrows(IOException.class, boot::recover);
            name = boot.box.unconfirmed().getFirst().getFileName().toString();
            assertEquals(0, boot.count("transfer_cursors"));
        }
        assertThrows(IOException.class, () -> resolve(root, name, 6));
        resolve(root, name, 4);
        child("REPLAY", true);
        inspectAndRecover(4, 1, 1, 4);
    }

    @Test void competingProcessCannotAcquireLease() throws Exception {
        try (var boot = new TransferLab(root)) {
            child("CONTENDER", false);
            boot.clean();
        }
        child("RESTART", false);
    }

    private void inspectAndRecover(int moved, int intents, int ready, int committed) throws Exception {
        String intent = null;
        try (var boot = new TransferLab(root)) {
            assertEquals(intents, boot.files(".intent").size());
            assertEquals(ready, boot.files(".ready").size());
            assertLedger(boot, committed);
            if (intents > ready) {
                for (int i = 0; i < 2; i++) assertThrows(IOException.class, boot::recover);
                var path = boot.box.unconfirmed().getFirst();
                assertEquals(5, boot.box.read(path).change());
                intent = path.getFileName().toString();
                assertLedger(boot, 0);
            }
        }
        if (intent != null) resolve(root, intent, moved);
        child("RESTART", false);
        try (var boot = new TransferLab(root)) {
            boot.recover(); // full startup after a separate process has already drained the files
            assertLedger(boot, moved);
            assertEquals(5 - moved, Integer.parseInt(Files.readString(root.resolve("remaining"))));
            boot.clean();
        }
    }

    private void assertLedger(TransferLab boot, int amount) throws Exception {
        int rows = amount == 0 ? 0 : 1;
        assertEquals(rows, boot.count("storage"));
        assertEquals(rows, boot.count("lifetime_player_totals"));
        assertEquals(rows, boot.count("transfer_cursors"));
        assertEquals(0, boot.count("admin_audit"));
        assertEquals(0, boot.count("tracked_items"));
        assertEquals(0, boot.count("network_members"));
        if (rows > 0) {
            assertEquals(amount, boot.sql("SELECT amount FROM nexus_storage WHERE uuid='" + A
                + "' AND world_group='builders' AND mode='player' AND material='STONE'"));
            assertEquals(amount, boot.sql("SELECT amount FROM nexus_lifetime_player_totals WHERE uuid='" + A + "'"));
            assertEquals(1, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
        }
    }

    private void child(String point, boolean abrupt) throws Exception {
        Files.deleteIfExists(root.resolve("shutdown"));
        Files.deleteIfExists(root.resolve("halted"));
        String cp = root.resolve("overlay") + File.pathSeparator
            + System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path args = Files.writeString(root.resolve("java.args"), "-cp\n\"" + cp.replace('\\', '/') + "\"\n");
        var log = root.resolve(point + ".log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "@" + args, TransferCrashChild.class.getName(), root.toString(), point)
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), point);
            assertEquals(abrupt ? TransferCrashChild.HALT : 0, process.exitValue(), Files.readString(log));
            assertEquals(!abrupt, Files.exists(root.resolve("shutdown")));
            assertEquals(point, Files.readString(root.resolve(abrupt ? "halted" : "shutdown")));
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    // Byte Buddy's bundled ASM comes from the existing test-only Mockito dependency.
    // The private overlay precedes target/classes ONLY for this child. Preserve original I/O calls.
    private void instrumentOutbox() throws IOException {
        boolean alternate = alternateSync();
        boolean writeThrough = (File.separatorChar == '\\') != alternate;
        String name = TransferOutbox.class.getName().replace('.', '/') + ".class";
        var output = root.resolve("overlay").resolve(name);
        Files.createDirectories(output.getParent());
        try (var input = TransferOutbox.class.getResourceAsStream("/" + name)) {
            var reader = new ClassReader(input);
            var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String method, String desc, String signature, String[] exceptions) {
                    var original = super.visitMethod(access, method, desc, signature, exceptions);
                    boolean write = method.equals("stageFile") || method.equals("moveFile");
                    if (!write && !method.equals("acknowledge")) return original;
                    return new MethodVisitor(Opcodes.ASM9, original) {
                        private int resizes;

                        @Override public void visitMethodInsn(int opcode, String owner, String call, String descriptor, boolean itf) {
                            if (owner.equals("java/nio/channels/FileChannel") && call.equals("open")) {
                                super.visitInsn(Opcodes.DUP);
                                super.visitInsn(writeThrough ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, TransferCrashChild.class.getName().replace('.', '/'),
                                    "checkSync", "([Ljava/nio/file/OpenOption;Z)V", false);
                            }
                            // SYNC completes with each write. Interrupt after close, before rename.
                            if (writeThrough && call.equals("move")) boundary("forced");
                            super.visitMethodInsn(opcode, owner, call, descriptor, itf);
                            if (alternate && call.equals("useWriteThrough")) {
                                super.visitInsn(Opcodes.ICONST_1);
                                super.visitInsn(Opcodes.IXOR);
                            }
                            String point = switch (call) {
                                case "createTempFile" -> "created";
                                case "setLength" -> ++resizes == 1 ? "expanded" : "reset";
                                case "write" -> "written";
                                case "force" -> "forced";
                                case "move" -> "moved";
                                case "discardIntent" -> "discarded";
                                default -> null;
                            };
                            if (point == null) return;
                            boundary(point);
                        }

                        private void boundary(String point) {
                            if (write) super.visitVarInsn(Opcodes.ALOAD, 0);
                            else super.visitInsn(Opcodes.ACONST_NULL);
                            super.visitLdcInsn(point);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, TransferCrashChild.class.getName().replace('.', '/'),
                                "boundary", "(Ljava/nio/file/Path;Ljava/lang/String;)V", false);
                        }
                    };
                }
            }, 0);
            Files.write(output, writer.toByteArray());
        }
    }
}

// Exercise the other file synchronization strategy in the same disposable child harness.
class AlternateSyncCrashTest extends TransferCrashTest {
    @Override boolean alternateSync() {
        return true;
    }
}
