# CLI operations

## Build provenance and compatibility

CLI `1.0.0-SNAPSHOT` uses JDK 25 and tests `ta4j-core` and `ta4j-examples` at `0.29.1-SNAPSHOT` from the pinned source commit. A newer snapshot with the same Maven version need not contain the same code. This baseline does not qualify a ta4j release or GPU execution.

For an isolated checkout without installed artifacts:

```bash
TA4J_SOURCE_EVIDENCE_FILE=.agents/logs/ta4j-prerequisite-source.txt \
  bash scripts/install-ta4j-prerequisites.sh
QUIET_BUILD_TIMEOUT_SECONDS=1200 bash scripts/run-full-build-quiet.sh --validate-only
```

Omit `--ref` to use `.github/ta4j-source-ref`, or set `TA4J_SOURCE_REF`. `--ref` wins over the environment, which wins over the checked-in file. `TA4J_SOURCE_REPOSITORY` defaults to `ta4j/ta4j` and accepts an explicit GitHub owner/repository. The bootstrap fetches and builds an isolated temporary source checkout, prints its immutable commit, and optionally records repository/requested ref/commit in the evidence file. It does not depend on a neighboring checkout. Forward a non-default local Maven repository with `-- -Dmaven.repo.local=<path>` and use that same repository for the subsequent CLI build.

GitHub CI follows this bootstrap before the independent CLI build. The workflow-dispatch source-ref input is an explicit override; normal builds use the checked-in file. Bind that file to a published immutable prerequisite commit before presenting an exact-head integration result. When a compatible upstream release becomes available, deliberately update the pinned versions and compatibility documentation rather than relying on whichever SNAPSHOT happens to exist locally.

## Packaged invocation

The executable is `target/ta4j-cli-1.0.0-SNAPSHOT-jar-with-dependencies.jar`. Use the complete filename on every platform; PowerShell does not expand a Java argument's wildcard like Bash does.

```bash
java -jar target/ta4j-cli-1.0.0-SNAPSHOT-jar-with-dependencies.jar --version
java -jar target/ta4j-cli-1.0.0-SNAPSHOT-jar-with-dependencies.jar catalog > target/catalog.json
java -Djava.awt.headless=true -jar target/ta4j-cli-1.0.0-SNAPSHOT-jar-with-dependencies.jar \
  strategy backtest \
  --data-file fixtures/AAPL-PT1D-20130102_20131231.csv \
  --strategy 'SMA(7,21)' \
  --output target/backtest.json \
  --chart target/backtest.jpg \
  --reproducible --error-format JSON
```

`catalog` emits JSON directly to stdout; unlike backtest workflows, it does not accept `--output` or `--reproducible`. Charts are opt-in JPEG files and do not open a display. The CSV and JSON fixtures are fixed owned demo/regression inputs, not live feeds. Keep real input files and output destinations separate; the CLI rejects collisions, including symlink aliases. No CLI command requires the main ta4j repository's dataset paths.

Use stdin explicitly as `--data-file - --data-format csv` or `json`. The CLI remains local-file-first; it is not a broker connection, service daemon, or data downloader. The executable JAR includes the `ta4jexamples.*` classes it needs from `ta4j-examples`; no separate runtime classpath is required.

## Automation and failure handling

Use `--error-format JSON` for machine-readable stderr: progress events (when requested) and the error envelope each occupy one line. Use `--reproducible` on workflows that expose it to omit volatile run metadata. With `--output`, the response goes to the selected file instead of stdout. Check the exit status before consuming artifacts: a previously completed file can survive a cancelled rerun, and a chart and its JSON report are not committed as a pair.

- Exit 0: the workflow completed; inspect `status` for an explicitly requested partial result.
- Exit 2: usage/validation failure, including malformed input and unsupported parameter combinations.
- Exit 74: unreadable input or another I/O failure.
- Exit 1: execution/software failure, including an all-failed batch or a rejected performance-comparison gate.

Batch execution does not silently ignore invalid input: opt into `--invalid-input skip` only when a partial result is acceptable. An all-failed execution still records available per-member failures and exits non-zero. Bounds on sweep size, forecast work, and performance measurements are part of the CLI contract, not performance promises.

Regular-file outputs are staged beside the destination and published with an atomic rename. If the process is killed, a `.ta4j-cli-*` staging file or directory may remain; ignore it and remove it once the process has exited. On Linux, install `getfacl` and `setfacl` (the `acl` package) if you replace write-only files with extended ACLs. If access controls cannot be preserved, the command fails without replacing the old result. These guarantees do not apply to stdout, pipes, or devices.

## Performance comparisons

`scripts/benchmark-performance-experiment.sh` compares two **standalone CLI** Git refs. Both must contain root `pom.xml` and the prerequisite bootstrap. It builds two temporary worktrees with separate local Maven repositories and installs each side's explicit upstream source ref before either measurement. Temporary worktrees/repositories are removed; native build failures propagate and generated measurement/comparison artifacts remain in the selected output directory.

For an upstream library comparison with one CLI harness, point both CLI refs at the same CLI commit and use `BENCHMARK_BASE_TA4J_REF` and `BENCHMARK_CANDIDATE_TA4J_REF`. The resolved upstream commits are recorded beside the base/candidate artifacts. `BENCHMARK_ORDER=base-first` is the default; repeat borderline results with `candidate-first`. Preserve the order file, source evidence, checksums, host/JVM metadata, and comparison JSON. The Kalman experiment synthesizes deterministic input internally; it does not read a main-repository dataset.

Both shell helpers support stock macOS Bash 3.2, including invocations without extra Maven arguments or upstream-ref overrides. The quiet runner reports aggregate test totals for successful and failing Maven runs. A single-order comparison is diagnostic evidence, not an order-independent performance qualification; an automated qualification caller must run and require successful comparisons in both orders.

## Troubleshooting

- Missing `org.ta4j` artifacts or parent POM: bootstrap the explicitly configured source revision into the same local Maven repository. A revision without all shared modules is incompatible, even if its version string matches.
- Compiler release 25 or enforcer failure: select JDK 25 and rerun with the repository wrapper. Later JDKs can exceed the pinned JaCoCo/SpotBugs class-file support even when the compiler target is 25.
- Gate timeout: inspect the retained `.agents/logs/` output; exit 124 is not success. Increase the explicit timeout for cold dependency resolution rather than skipping checks. All unit-test and coverage evidence comes from native Maven reports.
- Missing JPEG: inspect the command's error envelope, ensure the destination is writable, and use `-Djava.awt.headless=true` for displayless operation.
- Provider/driver errors in separate native library use: follow the upstream acceleration artifact's installation and hardware qualification instructions. This CLI bundles no acceleration provider and does not claim to accelerate its scalar commands.
