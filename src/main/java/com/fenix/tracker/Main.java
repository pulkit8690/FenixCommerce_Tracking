package com.fenix.tracker;

import com.fenix.tracker.cli.Root;
import picocli.CommandLine;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        System.exit(run(args));
    }

    public static int run(String... args) {
        Root root = new Root();
        try {
            return new CommandLine(root).setCaseInsensitiveEnumValuesAllowed(true).execute(args);
        } finally {
            root.close(); // release SQLite file handles (matters on Windows)
        }
    }
}
