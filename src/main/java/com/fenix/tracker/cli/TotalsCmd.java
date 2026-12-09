package com.fenix.tracker.cli;

import com.fenix.tracker.ingest.TotalsService;
import com.fenix.tracker.util.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.util.concurrent.Callable;

@Command(name = "totals", description = "Batch totals: tracked / duplicate / unsupported / invalid (plus shipments by status).")
class TotalsCmd implements Callable<Integer> {
    @ParentCommand Root root;
    @Option(names = "--batch", description = "Batch id (default: latest batch).") Long batch;
    @Option(names = "--all", description = "All batches combined.") boolean all;
    @Option(names = "--json", description = "JSON output.") boolean json;

    @Override
    public Integer call() {
        var svc = new TotalsService(root.db());
        Long b = all ? null : (batch != null ? batch : svc.latestBatch());
        if (!all && b == null) {
            System.out.println("No import batches yet. Run: import <file.csv>");
            return 0;
        }
        var t = svc.compute(b);
        if (json) System.out.println(Json.pretty(t));
        else TotalsService.print(t, System.out);
        return 0;
    }
}
