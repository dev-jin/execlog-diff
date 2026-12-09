# execlog-diff

Compares two [compact execution logs](https://bazel.build/remote/cache-remote#compare-logs)
of the same Bazel build and reports why spawns differ, grouped by root cause.

One changed environment variable or source file makes every downstream spawn
differ. Diffing the text form of two logs shows all of them. This tool reports
only the differences that aren't a consequence of another spawn, with the number
of spawns each one affects:

```
Spawns: 1250 before, 1250 after
Matched: 1004 identical, 246 different
Unmatched: 0 only before, 0 only after

Causes, by the number of matched spawns that differ because of them:

1. environment: PATH: "/usr/bin:/bin" -> "/usr/local/bin:/usr/bin:/bin"
   231 spawns taking 12m41s, first: CppCompile bazel-out/k8-fastbuild/bin/base/_objs/log/log.o [//base:log]

2. nondeterministic spawn: Genrule bazel-out/k8-fastbuild/bin/tools/stamp.h [//tools:stamp]
   15 spawns taking 48.120s, first: Genrule bazel-out/k8-fastbuild/bin/tools/stamp.h [//tools:stamp]
```

The time is the total time the affected spawns took in the second build. A
spawn is counted for every cause that affects it.

## Usage

Record a compact execution log of each build. Run `bazel clean` before each
build so that every action runs and shows up in the log:

```sh
bazel clean
bazel build //... --execution_log_compact_file=/tmp/before.log
# change something
bazel clean
bazel build //... --execution_log_compact_file=/tmp/after.log
```

Then compare the logs in one of two ways.

**Release jar**, needs Java 11 or newer:

```sh
java -jar execlog-diff.jar /tmp/before.log /tmp/after.log
```

**Bazel module**, once this module is in the
[Bazel Central Registry](https://registry.bazel.build/). Add to your
`MODULE.bazel`:

```python
bazel_dep(name = "execlog_diff", version = "1.0.0", dev_dependency = True)
```

and run:

```sh
bazel run @execlog_diff//:differ -- /tmp/before.log /tmp/after.log
```

Options:

| Option               | Effect                                                   |
| -------------------- | -------------------------------------------------------- |
| `--output_path=PATH` | Write the report to `PATH` instead of standard output.   |
| `--max_causes=N`     | Print at most `N` causes. The default is 20; 0 prints all. |
| `--log_path=PATH`    | Alternative to the positional arguments; give it twice.  |

## What it reports

Spawns are matched between the two logs by mnemonic and first output. For each
matched pair that differs, the tool finds out why and attributes the difference
to one of these causes:

*   `arguments`, `environment`, `platform`, `timeout`: the command line,
    environment variables, execution platform properties or timeout of a spawn
    differ.
*   `inputs`: paths were added to or removed from the inputs of a spawn.
*   `file`: the contents of a file differ and no spawn in the log produces the
    file. This is either a source file, the output of an action that doesn't
    run a spawn (such as a file write), or the output of an action that hit the
    persistent action cache and thus isn't part of the log. Running
    `bazel clean` before both builds avoids the latter.
*   `nondeterministic spawn`: a spawn with the same command line and inputs
    produced different outputs.
*   `unmatched spawns`: the contents of a file differ and the spawn producing it
    only exists in one of the logs.
*   `unknown`: the action digest of a spawn differs, but nothing that the tool
    compares does.

A changed input is attributed to the spawn that produced it, following symlink
actions and output directories, so causes propagate along the spawn graph and a
spawn whose inputs changed because an upstream spawn differs isn't reported as a
cause of its own.

## Limits

*   Only the compact log format is supported (`--execution_log_compact_file`).
*   Both logs must come from the same Bazel version, on the same platform and
    with the same output directory. Builds that use different output directories
    (for example because they ran on different platforms) have no spawns in
    common.
*   Text output only.

## Performance

Input sets are compared by a hash computed while reading the log and only
flattened for spawns whose set of input paths changed. Comparing two logs of a
966-spawn build of Bazel's own `//src/tools/execlog:parser` takes about 0.7 s
and peaks at 250 MB of heap.

For very large logs, raise the heap size: `java -Xmx4g -jar execlog-diff.jar ...`
or `bazel run @execlog_diff//:differ --jvm_flag=-Xmx4g -- ...`.

## Bazel versions

The log format is defined by [`proto/spawn.proto`](proto/spawn.proto), a copy
of Bazel's `src/main/protobuf/spawn.proto` at commit `475305611a` (Bazel 9.3).
The end-to-end test passes with Bazel 8.9.0 and 9.3.3; CI runs it against the
latest 8.x and 9.x releases.

## Building from source

```sh
bazel test //...
bazel build //:differ_deploy.jar   # the release jar, at bazel-bin/differ_deploy.jar
```

`scripts/integration_test.sh` builds a small example workspace twice, edits a
source file in between, and checks the report.

## Background

This started as a [proposal](https://github.com/bazelbuild/bazel/issues/33147)
to add the tool next to Bazel's execution log parser. The Bazel maintainers
preferred it in a separate repository, so here it is. It replaces the
documented procedure of converting both logs to text and diffing them, which
on a large build mostly shows consequences of the one difference that matters.

## License

Apache 2.0. `proto/spawn.proto` is copied from Bazel and keeps its original
copyright notice.
