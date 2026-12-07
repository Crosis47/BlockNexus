package com.example.blocknexus;

import java.nio.file.Path;

/** Offline reconciliation for a stopped server whose inventory save and outbox publication were interrupted. */
public final class TransferRecovery {
    private TransferRecovery() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1 && args.length != 3) {
            throw new IllegalArgumentException("Usage: TransferRecovery <BlockNexus data directory> [intent filename moved-amount]");
        }
        try (var outbox = new TransferOutbox(TransferOutbox.directory(Path.of(args[0])))) {
            outbox.acquire();
            if (args.length == 3) {
                int moved = Integer.parseInt(args[2]);
                if (args[1].endsWith(".filter")) outbox.filterCustody().resolve(args[1], moved);
                else outbox.resolve(args[1], moved);
                System.out.println("Resolved " + args[1] + " with " + args[2] + " moved items.");
                return;
            }
            for (Path file : outbox.unconfirmed()) {
                var entry = outbox.read(file);
                System.out.printf("%s player=%s group=%s mode=%s material=%s planned=%+d context=%s%n",
                    file.getFileName(), entry.player(), entry.bin().worldGroup(), entry.bin().mode(),
                    entry.bin().material(), entry.change(), entry.context());
            }
            for (var entry : outbox.filterCustody().entries()) {
                if (VoidFilterCustody.unconfirmed(entry)) System.out.println(VoidFilterCustody.describe(entry));
            }
        }
    }
}
