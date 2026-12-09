package com.fenix.tracker.cli;

import com.fenix.tracker.store.Reconciler;
import com.fenix.tracker.util.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.util.concurrent.Callable;

@Command(name = "reconcile", description = "Check input rows vs shipments vs jobs, and scan events for duplicates. Exit code 1 if any check fails.")
class ReconcileCmd implements Callable<Integer> {
    @ParentCommand Root root;
    @Option(names = "--json", description = "JSON output.") boolean json;

    @Override
    public Integer call() {
        var rep = new Reconciler(root.db()).run(root.clock().instant());
        if (json) {
            System.out.println(Json.pretty(rep));
            return rep.pass() ? 0 : 1;
        }
        print(rep, System.out);
        return rep.pass() ? 0 : 1;
    }

    static void print(Reconciler.Report rep, java.io.PrintStream out) {
        out.println("=== Reconciliation ===");
        for (var c : rep.checks()) out.printf("[%-4s] %-62s %s%n", c.level(), c.name(), c.detail());
        out.printf("%nShipments: %d | with >=1 successful fetch: %d | not yet fetched: %d%n", rep.shipments(), rep.withSuccessfulFetch(), rep.neverFetched());
        out.printf("Jobs by state: %s%n", rep.jobStates());
        out.println(rep.pass() ? "RESULT: PASS" : "RESULT: FAIL");
    }
}
