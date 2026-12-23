
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;


public class JvmOptionsParser {


    private static final String JAVA_VERSION = System.getProperty("java.version");
    private static final Pattern PATTERN = Pattern.compile("((?<start>\\d+)(?<range>-)?(?<end>\\d+)?:)?(?<option>-.*)$");
    private static final Pattern BLANK_LINE = Pattern.compile("\\s*");
    private static final Pattern WHITESPACE = Pattern.compile("\\s");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{[^}]*\\}");

    private static final String[] ENV_NAMES = {"ES_JAVA_OPTS", "JAVA_OPTS", "JVM_OPTS", "JAVA_OPTIONS", "JVM_OPTIONS"};

    /**
     * The name of the placeholder that resolves to the configuration directory of the JVM options that are being parsed.
     *
     * <p>Elasticsearch uses the same placeholder name. Since 8.x it resolves to the configuration directory that is being
     * parsed, see {@code JvmOptionsParser#determineJvmOptions} in elastic/elasticsearch. Before that it resolved to the
     * {@code ES_PATH_CONF} environment variable, which in an Elasticsearch installation always holds the very same directory.</p>
     */
    private static final String ES_PATH_CONF = "ES_PATH_CONF";

    /**
     * The name of the placeholder that resolves to the {@code ES_TMPDIR} environment variable.
     *
     * <p>Elasticsearch uses the same placeholder name, and ships a {@code jvm.options} that relies on it
     * ({@code -Djava.io.tmpdir=${ES_TMPDIR}}). Here it always resolves to the environment variable, because a standalone
     * parser has no temporary directory of its own to offer.</p>
     */
    private static final String ES_TMPDIR = "ES_TMPDIR";

    static int getJavaMajorVersion() {
        return getJavaMajorVersion(JAVA_VERSION);
    }

    /***
     * <a href="https://github.com/estekhin/awaitility/blob/322f87757955395c1dc69c86ee9ce8faf1577ce0/awaitility/src/main/java/org/awaitility/core/JavaVersionDetector.java">...</a>
     * @param javaVersion
     */
    static int getJavaMajorVersion(String javaVersion) {
        final String normalizedJavaVersion;
        if (javaVersion == null || javaVersion.isEmpty()) {
            // Fallback to java 8
            normalizedJavaVersion = "8";
        } else if (javaVersion.startsWith("1.")) {
            // "1.8.0_402" -> "8"
            final int dot = javaVersion.indexOf('.', 2);
            normalizedJavaVersion = javaVersion.substring(2, dot == -1 ? javaVersion.length() : dot);
        } else if (javaVersion.indexOf('.') != -1) {
            normalizedJavaVersion = javaVersion.substring(0, javaVersion.indexOf('.'));
        } else if (javaVersion.indexOf('-') != -1) {
            normalizedJavaVersion = javaVersion.substring(0, javaVersion.indexOf('-'));
        } else {
            normalizedJavaVersion = javaVersion;
        }
        try {
            return Integer.parseInt(normalizedJavaVersion);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("cannot determine the java major version from '" + javaVersion + "'", e);
        }
    }


    static List<String> substitutePlaceholders(final List<String> jvmOptions, final Map<String, String> substitutions) {
        final Map<String, String> placeholderSubstitutions = substitutions.entrySet()
                .stream()
                .filter(e -> e.getValue() != null)
                .collect(Collectors.toMap(e -> "${" + e.getKey() + "}", Map.Entry::getValue));
        return jvmOptions.stream().map(jvmOption -> {
            String actualJvmOption = jvmOption;
            int start = jvmOption.indexOf("${");
            if (start >= 0 && jvmOption.indexOf('}', start) > 0) {
                for (final Map.Entry<String, String> placeholderSubstitution : placeholderSubstitutions.entrySet()) {
                    actualJvmOption = actualJvmOption.replace(placeholderSubstitution.getKey(), placeholderSubstitution.getValue());
                }
            }
            return actualJvmOption;
        }).collect(Collectors.toList());
    }

    static void parse(
            final int javaMajorVersion,
            final BufferedReader br,
            final JvmOptionConsumer jvmOptionConsumer,
            final InvalidLineConsumer invalidLineConsumer
    ) throws IOException {
        int lineNumber = 0;
        while (true) {
            final String line = br.readLine();
            lineNumber++;
            if (line == null) {
                break;
            }
            if (line.startsWith("#")) {
                // lines beginning with "#" are treated as comments
                continue;
            }
            if (BLANK_LINE.matcher(line).matches()) {
                // skip blank lines
                continue;
            }
            final Matcher matcher = PATTERN.matcher(line);
            if (matcher.matches()) {
                final String start = matcher.group("start");
                final String end = matcher.group("end");
                if (start == null) {
                    // no range present, unconditionally apply the JVM option
                    jvmOptionConsumer.accept(line);
                } else {
                    final int lower;
                    try {
                        lower = Integer.parseInt(start);
                    } catch (final NumberFormatException e) {
                        invalidLineConsumer.accept(lineNumber, line);
                        continue;
                    }
                    final int upper;
                    if (matcher.group("range") == null) {
                        // no range is present, apply the JVM option to the specified major version only
                        upper = lower;
                    } else if (end == null) {
                        // a range of the form \\d+- is present, apply the JVM option to all major versions larger than the specified one
                        upper = Integer.MAX_VALUE;
                    } else {
                        // a range of the form \\d+-\\d+ is present, apply the JVM option to the specified range of major versions
                        try {
                            upper = Integer.parseInt(end);
                        } catch (final NumberFormatException e) {
                            invalidLineConsumer.accept(lineNumber, line);
                            continue;
                        }
                        if (upper < lower) {
                            invalidLineConsumer.accept(lineNumber, line);
                            continue;
                        }
                    }
                    if (lower <= javaMajorVersion && javaMajorVersion <= upper) {
                        jvmOptionConsumer.accept(matcher.group("option"));
                    }
                }
            } else {
                invalidLineConsumer.accept(lineNumber, line);
            }
        }
    }

    /**
     * The main entry point. The exit code is 0 if the JVM options were successfully parsed, otherwise the exit code is 1. If an
     * improperly formatted line is discovered, the line is output to standard error.
     *
     * <p>Nothing is ever written to standard output unless the whole set of JVM options could be determined: the output is meant
     * to be consumed by a shell, and a partially written command line is worse than no command line at all.</p>
     *
     * @param args the args to the program, which should consist of a single option, the path to the configuration directory or
     *             to a single JVM options file. If it is omitted, the {@code ES_PATH_CONF} environment variable is used.
     */
    public static void main(final String[] args) {
        try {
            final JvmOptionsParser parser = new JvmOptionsParser();
            final List<String> jvmOptions = parser.determineJvmOptions(args);
            Launchers.outPrintln(String.join(" ", jvmOptions));
            Launchers.exit(0);
        } catch (final JvmOptionsException e) {
            Launchers.errPrintln(e.getMessage());
            Launchers.exit(1);
        } catch (final IOException e) {
            Launchers.errPrintln("failed to read the JVM options: " + e.getMessage());
            Launchers.exit(1);
        }
    }

    /**
     * Reads the JVM options from the configuration directory or file, appends the options given by the environment, substitutes
     * the placeholders and makes sure that the result can be handed over to a JVM.
     *
     * @param args the arguments of the program
     * @return the JVM options, in the order in which they have to be passed to the JVM
     * @throws IOException if one of the files cannot be read
     * @throws JvmOptionsException if the arguments, the files or the options themselves are not usable
     */
    List<String> determineJvmOptions(final String[] args) throws IOException, JvmOptionsException {
        final Path config = resolveConfigPath(args);
        final List<String> jvmOptions = readJvmOptionsFiles(config);
        jvmOptions.addAll(readEnvironmentOptions());
        final List<String> substitutedJvmOptions = substitutePlaceholders(jvmOptions, buildSubstitutions(config));
        validate(substitutedJvmOptions);
        return substitutedJvmOptions;
    }

    /**
     * Determines the path of the JVM options to read.
     *
     * <p>Elasticsearch always passes the configuration directory explicitly, and has no default for it either; the default
     * lives in the packaging of the distribution, not in the parser. The same holds here: the path has to be given, either as
     * the argument of the program or through the {@code ES_PATH_CONF} environment variable, and a path that does not exist is
     * an error rather than an empty set of JVM options.</p>
     *
     * @param args the arguments of the program
     * @return the absolute path of the configuration directory or of the JVM options file
     * @throws JvmOptionsException if no usable path was given
     */
    static Path resolveConfigPath(final String[] args) throws JvmOptionsException {
        if (args.length > 1) {
            throw new JvmOptionsException(
                    "expected at most one argument specifying the path to the configuration directory or file, but was "
                            + Arrays.toString(args)
            );
        }

        final String rawPath = args.length == 1 ? args[0] : System.getenv(ES_PATH_CONF);
        if (rawPath == null || rawPath.trim().isEmpty()) {
            throw new JvmOptionsException(
                    "no configuration path given: pass it as the only argument or set the " + ES_PATH_CONF + " environment variable"
            );
        }

        final Path config;
        try {
            config = Paths.get(rawPath);
        } catch (final InvalidPathException e) {
            throw new JvmOptionsException("invalid configuration path '" + rawPath + "': " + e.getMessage(), e);
        }

        if (!Files.exists(config)) {
            throw new JvmOptionsException("configuration path does not exist: " + config);
        }
        if (!Files.isDirectory(config) && !Files.isRegularFile(config)) {
            throw new JvmOptionsException("configuration path is neither a directory nor a regular file: " + config);
        }

        // absolute, so that the parent directory of a file is always available
        return config.toAbsolutePath().normalize();
    }

    /**
     * The placeholders that are substituted in the JVM options.
     *
     * @param config the configuration directory or file that is being parsed
     * @return the placeholder substitutions
     */
    static Map<String, String> buildSubstitutions(final Path config) {
        final Map<String, String> substitutions = new HashMap<>();
        substitutions.put(ES_PATH_CONF, configDirectory(config).toString());
        final String tmpDir = System.getenv(ES_TMPDIR);
        if (tmpDir != null && !tmpDir.isEmpty()) {
            substitutions.put(ES_TMPDIR, tmpDir);
        }
        return substitutions;
    }

    /**
     * The configuration directory of the given path. A directory is its own configuration directory, a file lives in one.
     *
     * @param config the configuration directory or file
     * @return the configuration directory
     */
    static Path configDirectory(final Path config) {
        return Files.isDirectory(config) ? config : config.getParent();
    }

    /**
     * The JVM options given by the environment. They are appended after the ones that were read from the files, so that they
     * win over the files.
     *
     * @return the JVM options of the environment
     */
    static List<String> readEnvironmentOptions() {
        final List<String> jvmOptions = new ArrayList<>();
        for (final String envName : ENV_NAMES) {
            final String envValue = System.getenv(envName);
            if (envValue != null) {
                jvmOptions.addAll(
                        Arrays.stream(envValue.split("\\s+")).filter(s -> !s.trim().isEmpty()).collect(Collectors.toList())
                );
            }
        }
        return jvmOptions;
    }

    /**
     * Makes sure that the JVM options can be handed over to a JVM.
     *
     * <p>A placeholder that could not be resolved is left in place by Elasticsearch, which lets the JVM reject the option
     * later on. Here the options are printed on standard output and are meant to be used as a command line, so an unresolved
     * placeholder is reported instead: it is a configuration mistake that cannot start a JVM anyway. The same goes for an
     * option that contains whitespace, because the options are separated by spaces.</p>
     *
     * @param jvmOptions the JVM options
     * @throws JvmOptionsException if one of the options cannot be used
     */
    static void validate(final List<String> jvmOptions) throws JvmOptionsException {
        for (final String jvmOption : jvmOptions) {
            final Matcher placeholder = PLACEHOLDER.matcher(jvmOption);
            if (placeholder.find()) {
                throw new JvmOptionsException(String.format(
                        Locale.ROOT,
                        "unresolved placeholder %s in JVM option [%s], known placeholders are %s and %s",
                        placeholder.group(),
                        jvmOption,
                        ES_PATH_CONF,
                        ES_TMPDIR
                ));
            }
            if (WHITESPACE.matcher(jvmOption).find()) {
                throw new JvmOptionsException(String.format(
                        Locale.ROOT,
                        "JVM option [%s] contains whitespace, which cannot be represented in the space separated output",
                        jvmOption
                ));
            }
        }
    }

    /**
     * <a href="https://github.com/elastic/elasticsearch/blob/v7.17.23/distribution/tools/launchers/src/main/java/org/elasticsearch/tools/launchers/JvmOptionsParser.java">...</a>
     *
     * @param config the configuration directory or the JVM options file
     * @return the JVM options of the files
     * @throws IOException if one of the files cannot be read
     * @throws JvmOptionsException if one of the files does not exist or contains improperly formatted lines
     */
    List<String> readJvmOptionsFiles(final Path config) throws IOException, JvmOptionsException {
        final ArrayList<Path> jvmOptionsFiles = new ArrayList<>();
        final Path jvmOptionsDirectory;

        if (Files.isDirectory(config)) {
            jvmOptionsFiles.add(config.resolve("jvm.options"));
            jvmOptionsDirectory = config.resolve("jvm.options.d");
        } else {
            jvmOptionsFiles.add(config);
            jvmOptionsDirectory = config.getParent().resolve("jvm.options.d");
        }

        // the directory is optional, Elasticsearch only reads it when it is there
        if (Files.isDirectory(jvmOptionsDirectory)) {
            try (DirectoryStream<Path> jvmOptionsDirectoryStream = Files.newDirectoryStream(jvmOptionsDirectory, "*.options")) {
                // collect the matching JVM options files after sorting them by Path::compareTo
                StreamSupport.stream(jvmOptionsDirectoryStream.spliterator(), false).sorted().forEach(jvmOptionsFiles::add);
            }
        }

        final int javaMajorVersion;
        try {
            javaMajorVersion = getJavaMajorVersion();
        } catch (final IllegalArgumentException e) {
            throw new JvmOptionsException(e.getMessage(), e);
        }

        final List<String> jvmOptions = new ArrayList<>();
        final Map<Path, SortedMap<Integer, String>> invalidLinesByFile = new LinkedHashMap<>();

        for (final Path jvmOptionsFile : jvmOptionsFiles) {
            if (!Files.isRegularFile(jvmOptionsFile)) {
                throw new JvmOptionsException("JVM options file does not exist: " + jvmOptionsFile);
            }
            final SortedMap<Integer, String> invalidLines = new TreeMap<>();
            try (
                    InputStream is = Files.newInputStream(jvmOptionsFile);
                    Reader reader = new InputStreamReader(is, StandardCharsets.UTF_8);
                    BufferedReader br = new BufferedReader(reader)
            ) {
                parse(javaMajorVersion, br, jvmOptions::add, invalidLines::put);
            } catch (final IOException e) {
                throw new JvmOptionsException("failed to read the JVM options file " + jvmOptionsFile + ": " + e.getMessage(), e);
            }
            if (!invalidLines.isEmpty()) {
                invalidLinesByFile.put(jvmOptionsFile, invalidLines);
            }
        }

        if (!invalidLinesByFile.isEmpty()) {
            // report the errors of every file, not only of the first one
            throw new JvmOptionsFileParserException(invalidLinesByFile);
        }
        return jvmOptions;
    }


    /**
     * Callback for valid JVM options.
     */
    interface JvmOptionConsumer {
        /**
         * Invoked when a line in the JVM options file matches the specified syntax and the specified major version.
         *
         * @param jvmOption the matching JVM option
         */
        void accept(String jvmOption);
    }

    /**
     * Callback for invalid lines in the JVM options.
     */
    interface InvalidLineConsumer {
        /**
         * Invoked when a line in the JVM options does not match the specified syntax.
         */
        void accept(int lineNumber, String line);
    }

    /**
     * An error in the configuration of the JVM options. The message is meant to be shown to the user as is.
     */
    static class JvmOptionsException extends Exception {

        JvmOptionsException(final String message) {
            super(message);
        }

        JvmOptionsException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    static class JvmOptionsFileParserException extends JvmOptionsException {

        private final Map<Path, SortedMap<Integer, String>> invalidLinesByFile;

        JvmOptionsFileParserException(final Map<Path, SortedMap<Integer, String>> invalidLinesByFile) {
            super(formatMessage(invalidLinesByFile));
            this.invalidLinesByFile = invalidLinesByFile;
        }

        Map<Path, SortedMap<Integer, String>> invalidLinesByFile() {
            return invalidLinesByFile;
        }

        private static String formatMessage(final Map<Path, SortedMap<Integer, String>> invalidLinesByFile) {
            int errorCount = 0;
            for (final SortedMap<Integer, String> invalidLines : invalidLinesByFile.values()) {
                errorCount += invalidLines.size();
            }

            final StringBuilder message = new StringBuilder(String.format(
                    Locale.ROOT,
                    "encountered [%d] error%s parsing:",
                    errorCount,
                    errorCount == 1 ? "" : "s"
            ));

            int count = 0;
            for (final Map.Entry<Path, SortedMap<Integer, String>> fileEntry : invalidLinesByFile.entrySet()) {
                for (final Map.Entry<Integer, String> lineEntry : fileEntry.getValue().entrySet()) {
                    count++;
                    message.append(System.lineSeparator());
                    message.append(String.format(
                            Locale.ROOT,
                            "[%d]: encountered improperly formatted JVM option in [%s] on line number [%d]: [%s]",
                            count,
                            fileEntry.getKey(),
                            lineEntry.getKey(),
                            lineEntry.getValue()
                    ));
                }
            }
            return message.toString();
        }
    }

    static final class Launchers {

        /**
         * Prints a string and terminates the line on standard output.
         *
         * @param message the message to print
         */
        static void outPrintln(final String message) {
            System.out.println(message);
        }

        /**
         * Prints a string and terminates the line on standard error.
         *
         * @param message the message to print
         */
        static void errPrintln(final String message) {
            System.err.println(message);
        }

        /**
         * Exit the VM with the specified status.
         *
         * @param status the status
         */
        static void exit(final int status) {
            System.exit(status);
        }
    }

}
