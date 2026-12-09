package com.fenix.tracker.cli;

import com.fenix.tracker.util.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

import java.util.concurrent.Callable;

@Command(name = "show", description = "Show one shipment: status, expected date, full scan history, last successful check, next scheduled check. "
        + "Prints the full tracking number (local use only).")
class ShowCmd implements Callable<Integer> {
    @ParentCommand Root root;
    @Parameters(index = "0", description = "Tracking number.") String tracking;
    @Option(names = "--json", description = "JSON output.") boolean json;
    @Option(names = "--fetches", description = "Also list recent fetch attempts.") boolean fetches;

    @Override
    public Integer call() {
        var db = root.db();
        var s = ShowReport.find(db, tracking);
        if (s == null) {
            System.err.println("No shipment with that tracking number.");
            return 1;
        }
        if (json) System.out.println(Json.pretty(ShowReport.data(db, s, root.config())));
        else ShowReport.print(db, s, root.config(), System.out, fetches);
        return 0;
    }
}
