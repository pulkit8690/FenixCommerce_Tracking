package com.fenix.tracker.cli;

import com.fenix.tracker.ingest.CsvImporter;
import com.fenix.tracker.ingest.TotalsService;
import com.fenix.tracker.util.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;

@Command(name = "import", description = "Import a CSV of tracking numbers (columns: carrier, tracking_number, timezone; aliases accepted).")
class ImportCmd implements Callable<Integer> {
    @ParentCommand Root root;
    @Parameters(index = "0", description = "CSV file.") Path file;
    @Option(names = "--force", description = "Re-import even if a file with identical content was imported before.") boolean force;
    @Option(names = "--json", description = "JSON output.") boolean json;

    @Override
    public Integer call() throws Exception {
        if (!Files.isReadable(file)) {
            System.err.println("Cannot read file: " + file);
            return 2;
        }
        var importer = new CsvImporter(root.db(), root.clock());
        var res = importer.importFile(file, force);
        var totals = new TotalsService(root.db());
        var t = totals.compute(res.batchId());
        if (json) {
            System.out.println(Json.pretty(t));
            return 0;
        }
        if (res.alreadyImported()) {
            System.out.println("This exact file was already imported as batch " + res.batchId()
                    + " - nothing changed (idempotent). Use --force to re-record it.");
        } else {
            System.out.println("Imported " + file.getFileName() + " as batch " + res.batchId());
        }
        TotalsService.print(t, System.out);
        return 0;
    }
}
