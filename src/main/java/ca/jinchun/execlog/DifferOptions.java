package ca.jinchun.execlog;

import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/** The command line of the differ. */
record DifferOptions(
    ImmutableList<String> logPaths, @Nullable String outputPath, int maxCauses, boolean help) {

  static final int DEFAULT_MAX_CAUSES = 20;

  static final String USAGE =
      """
      Usage: differ [OPTION]... BEFORE_LOG AFTER_LOG

      Compares two compact execution logs of the same build and reports why spawns in
      AFTER_LOG differ from their counterparts in BEFORE_LOG.

      Options:
        --output_path=PATH  Write the report to PATH instead of standard output.
        --max_causes=N      Print at most N causes. The default is 20; 0 prints all.
        --log_path=PATH     Alternative to BEFORE_LOG and AFTER_LOG; must be given twice.
        --help              Print this message and exit.
      """;

  /**
   * Parses a command line.
   *
   * <p>An option's value may follow it either after {@code =} or as the next argument. {@code --}
   * ends the options; everything after it is a log path.
   *
   * @throws IllegalArgumentException if the command line is invalid, with a message that says why
   */
  static DifferOptions parse(String[] args) {
    List<String> logPaths = new ArrayList<>();
    String outputPath = null;
    int maxCauses = DEFAULT_MAX_CAUSES;
    boolean onlyPositional = false;

    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      if (onlyPositional || !arg.startsWith("--")) {
        logPaths.add(arg);
        continue;
      }
      if (arg.equals("--")) {
        onlyPositional = true;
        continue;
      }
      if (arg.equals("--help")) {
        return new DifferOptions(ImmutableList.of(), null, DEFAULT_MAX_CAUSES, true);
      }

      int eq = arg.indexOf('=');
      String name = eq < 0 ? arg : arg.substring(0, eq);
      String value;
      if (eq >= 0) {
        value = arg.substring(eq + 1);
      } else if (i + 1 < args.length) {
        value = args[++i];
      } else {
        throw new IllegalArgumentException(name + " requires a value.");
      }

      switch (name) {
        case "--log_path" -> logPaths.add(value);
        case "--output_path" -> outputPath = value;
        case "--max_causes" -> {
          try {
            maxCauses = Integer.parseInt(value);
          } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                "--max_causes must be an integer, got '" + value + "'.");
          }
          if (maxCauses < 0) {
            throw new IllegalArgumentException("--max_causes must not be negative.");
          }
        }
        default -> throw new IllegalArgumentException("Unknown option " + name + ".");
      }
    }

    if (logPaths.size() != 2) {
      throw new IllegalArgumentException(
          "Exactly two logs expected, got " + logPaths.size() + ".");
    }
    return new DifferOptions(ImmutableList.copyOf(logPaths), outputPath, maxCauses, false);
  }
}
