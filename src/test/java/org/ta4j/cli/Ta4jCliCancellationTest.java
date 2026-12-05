/*
 * SPDX-License-Identifier: MIT
 */
package org.ta4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cancels a real CLI process while it is blocked reading bar data from stdin.
 * <p>
 * Readiness is observed, not slept for: the CLI spools stdin to a
 * {@code ta4j-cli-stdin-*} file in {@code java.io.tmpdir} before it reads, and
 * that file growing proves the process is inside the read. The process is
 * stopped with {@link Process#destroy()}, which is SIGTERM on POSIX and a
 * forced termination on Windows; the spool cleanup assertion is therefore only
 * made where a graceful termination signal exists.
 */
class Ta4jCliCancellationTest {

    private static final Duration BOUND = Duration.ofSeconds(60);

    @TempDir
    Path tempDir;

    @Test
    public void terminatingARunningBacktestLeavesNoCompleteLookingArtifactOrChildren() throws Exception {
        Path jvmTmp = Files.createDirectories(tempDir.resolve("jvm-tmp"));
        Path artifacts = Files.createDirectories(tempDir.resolve("artifacts"));
        Path stdoutLog = tempDir.resolve("stdout.log");
        Path stderrLog = tempDir.resolve("stderr.log");
        Path output = artifacts.resolve("backtest.json");
        Path chart = artifacts.resolve("backtest.jpg");
        String javaBinary = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        List<String> command = List.of(javaBinary, "-Djava.io.tmpdir=" + jvmTmp, "-Djava.awt.headless=true", "-cp",
                System.getProperty("java.class.path"), Ta4jCli.class.getName(), "strategy", "backtest", "--data-file",
                "-", "--data-format", "csv", "--strategy", "SMA(7,21)", "--output", output.toString(), "--chart",
                chart.toString());
        Process process = new ProcessBuilder(command).redirectOutput(stdoutLog.toFile())
                .redirectError(stderrLog.toFile())
                .start();
        try {
            byte[] partialInput = "date,open,high,low,close,volume\n2013-01-02,10,11,9,10.5,100\n"
                    .getBytes(StandardCharsets.UTF_8);
            OutputStream stdin = process.getOutputStream();
            stdin.write(partialInput);
            stdin.flush();
            // Stdin stays open, so the command cannot finish: it is blocked mid-read.
            await("CLI to spool partial stdin", () -> spoolSize(jvmTmp) >= partialInput.length, process);

            List<ProcessHandle> descendants = process.descendants().toList();
            process.destroy();
            assertThat(process.waitFor(BOUND.toSeconds(), TimeUnit.SECONDS)).as("process exits after destroy").isTrue();

            assertThat(process.exitValue()).isNotZero();
            assertThat(descendants).noneMatch(ProcessHandle::isAlive);
            assertThat(process.descendants()).isEmpty();
            assertThat(Files.readString(stdoutLog)).isEmpty();
            assertThat(output).doesNotExist();
            assertThat(chart).doesNotExist();
            try (Stream<Path> leftovers = Files.list(artifacts)) {
                assertThat(leftovers).isEmpty();
            }
            if (!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win")) {
                try (Stream<Path> spool = Files.list(jvmTmp)) {
                    assertThat(spool.map(path -> path.getFileName().toString()).toList())
                            .noneMatch(name -> name.startsWith("ta4j-cli-stdin-"));
                }
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(BOUND.toSeconds(), TimeUnit.SECONDS);
            }
        }
    }

    private static long spoolSize(Path directory) {
        try (Stream<Path> files = Files.list(directory)) {
            Path spool = files.filter(path -> path.getFileName().toString().startsWith("ta4j-cli-stdin-"))
                    .findFirst()
                    .orElse(null);
            return spool == null ? -1 : Files.size(spool);
        } catch (IOException exception) {
            return -1;
        }
    }

    private static void await(String description, BooleanSupplier condition, Process process)
            throws InterruptedException {
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(process.isAlive()).as("process must stay alive while waiting for %s", description).isTrue();
            assertThat(System.nanoTime()).as("deadline waiting for %s", description).isLessThan(deadline);
            Thread.sleep(10);
        }
    }
}
