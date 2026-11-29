package englishtokif;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Support for the unit tests of the command lines: runs a class's main method and captures
 * what it prints, and makes the files the tests read.
 *
 * <p>A command line is run either in this Java process ({@link #run}), with standard output
 * and standard error captured, or in a new Java process ({@link #fork}), for commands that
 * end the process with System.exit, keep settings in static fields, or read standard input
 * at length. The tests are run from the project's folder (see run-tests.sh), so the
 * project's files are found by relative paths: sumo.grammar, data/, tools/ and test/data/.</p>
 *
 * <p>Fixtures: {@link #sumoGrammar} is the project's full grammar; {@link #miniSumo} is a
 * folder made once per test run that holds a tiny knowledge base (test/data/tiny.kif, as
 * Merge.kif) and a grammar built from it with the tiny WordNet files of
 * test/data/WordNetMappings. The tiny grammar records its SUMO files, as a grammar built from
 * a SUMO checkout does, so that the commands that load sigma-rs can be run with the mock
 * sigma-rs of tools/mock_sigma.py.</p>
 */
public final class Cli {

    /** What a command printed: standard output, standard error (without the JVM's notices) and the exit status. */
    public record Output(String out, String err, int exit) {
        @Override public String toString() { return "exit " + exit + "\n--- out:\n" + out + "\n--- err:\n" + err; }
    }

    /** A main method. */
    @FunctionalInterface
    public interface MainMethod { void run(String[] args) throws Exception; }

    private static Path miniSumo;

    /**
     * An empty folder used as NL2KIF's home (the system property nl2kif.home) by every test,
     * in this process and in the processes it starts, so that the user's own answer about
     * Frontier model LLM, and an API key kept in ~/.nl2kif, are never used by the tests.
     */
    static final Path HOME;

    static {
        try {
            HOME = Files.createTempDirectory("nl2kif-test-home");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
        System.setProperty("nl2kif.home", HOME.toString());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> deleteTree(HOME)));
    }

    private Cli() {}

    //=======================================
    /**
     * Run a main method in this process and capture what it prints. Side effect: standard
     * output, standard error and standard input are replaced while it runs.
     *
     * @param main the main method
     * @param args its arguments
     * @return what it printed (exit 0, or 1 if it threw an exception, which is in err)
     */
    public static Output run(MainMethod main, String... args) {
        return runWithInput("", main, args);
    }

    //=======================================
    /**
     * Run a main method in this process with some standard input, and capture what it
     * prints. Side effect: standard output, standard error and standard input are replaced
     * while it runs.
     *
     * @param input the standard input
     * @param main the main method
     * @param args its arguments
     * @return what it printed (exit 0, or 1 if it threw an exception, which is in err)
     */
    public static synchronized Output runWithInput(String input, MainMethod main, String... args) {
        PrintStream oldOut = System.out, oldErr = System.err;
        InputStream oldIn = System.in;
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        int exit = 0;
        try (PrintStream newOut = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream newErr = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            System.setOut(newOut);
            System.setErr(newErr);
            System.setIn(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
            try {
                main.run(args);
            } catch (Exception error) {
                error.printStackTrace(newErr);
                exit = 1;
            }
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
            System.setIn(oldIn);
        }
        return new Output(out.toString(StandardCharsets.UTF_8), clean(err.toString(StandardCharsets.UTF_8)), exit);
    }

    //=======================================
    /**
     * Run a class's main method in a new Java process, with this process's class path, in
     * the project's folder.
     *
     * @param input the standard input
     * @param className the class, without its package (Main, Chat ...)
     * @param args its arguments
     * @return what it printed, and its exit status
     * @throws IOException if the process cannot be run, or runs for more than five minutes
     * @throws InterruptedException if the wait is interrupted
     */
    public static Output fork(String input, String className, String... args) throws IOException, InterruptedException {
        return fork(java.util.Map.of(), input, className, args);
    }

    //=======================================
    /**
     * Run a class's main method in a new Java process with some system properties (and
     * nl2kif.home set to {@link #HOME} unless they set it), with this process's class path,
     * in the project's folder.
     *
     * @param properties the system properties, such as nl2kif.anthropic.url
     * @param input the standard input
     * @param className the class, without its package (Main, Chat ...)
     * @param args its arguments
     * @return what it printed, and its exit status
     * @throws IOException if the process cannot be run, or runs for more than five minutes
     * @throws InterruptedException if the wait is interrupted
     */
    public static Output fork(java.util.Map<String, String> properties, String input, String className, String... args)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        java.util.Map<String, String> props = new java.util.TreeMap<>(properties);
        props.putIfAbsent("nl2kif.home", HOME.toString());
        props.forEach((key, value) -> command.add("-D" + key + "=" + value));
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), "englishtokif." + className));
        command.addAll(List.of(args));
        Path outFile = Files.createTempFile("nl2kif-test", ".out"), errFile = Files.createTempFile("nl2kif-test", ".err");
        try {
            Process process = new ProcessBuilder(command).redirectOutput(outFile.toFile()).redirectError(errFile.toFile()).start();
            try (var stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            } catch (IOException closed) {
                // the program need not read its input
            }
            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException(className + " ran for more than five minutes");
            }
            return new Output(Files.readString(outFile), clean(Files.readString(errFile)), process.exitValue());
        } finally {
            Files.deleteIfExists(outFile);
            Files.deleteIfExists(errFile);
        }
    }

    //=======================================
    /**
     * Remove the notices the Java launcher prints about environment options.
     *
     * @param text standard error
     * @return the text without them
     */
    private static String clean(String text) {
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n", -1))
            if (!line.startsWith("Picked up ")) out.append(line).append('\n');
        return out.toString().strip();
    }

    /** A running mock of the provider's API (tools/mock_frontier_server.py), stopped when closed. */
    public record MockFrontier(Process process, String url) implements AutoCloseable {
        @Override public void close() { process.destroy(); }
    }

    //=======================================
    /**
     * Start the mock of the provider's API on a free port. Side effect: starts a Python process.
     *
     * @param used the share of the token budget each reply reports, in turn (the last
     *        repeats), such as "0.55,0.8,0.97"
     * @param unified whether to report a subscription's unified headers instead of token limits
     * @return the running mock, and its address
     * @throws IOException if it cannot be started
     */
    public static MockFrontier mockFrontier(String used, boolean unified) throws IOException {
        return mockFrontier(used, unified, null);
    }

    //=======================================
    /**
     * Start the mock of the provider's API on a free port, answering every request with an
     * error. Side effect: starts a Python process.
     *
     * @param used the share of the token budget each reply reports, in turn
     * @param unified whether to report a subscription's unified headers instead of token limits
     * @param error "credit" (an account with no credits), "key" (a key that is not valid), or null
     * @return the running mock, and its address
     * @throws IOException if it cannot be started
     */
    public static MockFrontier mockFrontier(String used, boolean unified, String error) throws IOException {
        ProcessBuilder builder = new ProcessBuilder("python3", "tools/mock_frontier_server.py", "0").redirectErrorStream(true);
        builder.environment().put("MOCK_FRONTIER_USED", used);
        if (unified) builder.environment().put("MOCK_FRONTIER_UNIFIED", "1");
        if (error != null) builder.environment().put("MOCK_FRONTIER_ERROR", error);
        Process process = builder.start();
        String line = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)).readLine();
        if (line == null || !line.startsWith("listening on ")) {
            process.destroy();
            throw new IOException("the mock Frontier model LLM server did not start: " + line);
        }
        return new MockFrontier(process, "http://127.0.0.1:" + line.substring("listening on ".length()).strip());
    }

    //=======================================
    /**
     * Make a folder to use as NL2KIF's home in which Frontier model LLM is authorized and an API key kept
     * (a made-up one, which the mock accepts). Side effect: writes the two files.
     *
     * @param dir the folder
     * @return the folder
     * @throws IOException if the files cannot be written
     */
    public static Path authorizedHome(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("frontier.properties"), "provider=frontier\nmodel=test-model\nauthorized=yes\n");
        Files.writeString(dir.resolve("anthropic-api-key"), "sk-ant-test-key\n");
        return dir;
    }

    //=======================================
    /**
     * Run a main method in this process with NL2KIF's home and the API's address set (and
     * restored afterwards). Side effect: the system properties nl2kif.home and
     * nl2kif.anthropic.url are set while it runs.
     *
     * @param home NL2KIF's home
     * @param url the API's address, or null
     * @param input the standard input
     * @param main the main method
     * @param args its arguments
     * @return what it printed
     */
    public static synchronized Output runAt(Path home, String url, String input, MainMethod main, String... args) {
        String oldUrl = System.getProperty("nl2kif.anthropic.url");
        System.setProperty("nl2kif.home", home.toString());
        if (url != null) System.setProperty("nl2kif.anthropic.url", url);
        try {
            return runWithInput(input, main, args);
        } finally {
            System.setProperty("nl2kif.home", HOME.toString());
            if (oldUrl == null) System.clearProperty("nl2kif.anthropic.url"); else System.setProperty("nl2kif.anthropic.url", oldUrl);
        }
    }

    //=======================================
    /**
     * The project's full grammar.
     *
     * @return the path of sumo.grammar
     */
    public static String sumoGrammar() { return "sumo.grammar"; }

    //=======================================
    /**
     * The mock sigma-rs program.
     *
     * @return its path
     */
    public static String mockSigma() { return "tools/mock_sigma.py"; }

    //=======================================
    /**
     * The mock Vampire program.
     *
     * @return its path
     */
    public static String mockVampire() { return "tools/mock_vampire.py"; }

    //=======================================
    /**
     * The folder of a tiny SUMO: Merge.kif (test/data/tiny.kif) and t.grammar built from it.
     * It is made the first time it is asked for, and deleted when the tests end. Side
     * effects: makes the folder and builds the grammar.
     *
     * @return the folder
     * @throws IOException if it cannot be made
     */
    public static synchronized Path miniSumo() throws IOException {
        if (miniSumo != null) return miniSumo;
        Path dir = Files.createTempDirectory("nl2kif-mini-sumo");
        Files.copy(Path.of("test/data/tiny.kif"), dir.resolve("Merge.kif"));
        Output built = run(Main::main, "build", dir.resolve("t.grammar").toString(), dir.toString(),
                           "--wordnet", "test/data/WordNetMappings");
        if (!Files.exists(dir.resolve("t.grammar"))) throw new IOException("the tiny grammar was not built:\n" + built);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> deleteTree(dir)));
        miniSumo = dir;
        return dir;
    }

    //=======================================
    /**
     * The tiny grammar built from {@link #miniSumo}.
     *
     * @return its path
     * @throws IOException if it cannot be made
     */
    public static String tinyGrammar() throws IOException { return miniSumo().resolve("t.grammar").toString(); }

    //=======================================
    /**
     * Delete a folder and everything in it, ignoring failures.
     *
     * @param dir the folder
     */
    public static void deleteTree(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException ignored) {
            // best effort
        }
    }

    //=======================================
    /**
     * Run the support class's own check: build the tiny grammar and print where it is.
     *
     * @param args none
     * @throws IOException if the grammar cannot be built
     */
    public static void main(String[] args) throws IOException {
        System.out.println(tinyGrammar());
    }
}
