package com.fenix.tracker.cli;

import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;

import java.util.concurrent.Callable;

@Command(name = "config", description = "Print the effective configuration (defaults + file + env + --set).")
class ConfigCmd implements Callable<Integer> {
    @ParentCommand Root root;

    @Override
    public Integer call() {
        root.config().asMap().forEach((k, v) -> System.out.println(k + "=" + v));
        return 0;
    }
}
