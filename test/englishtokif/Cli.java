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
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                                       "-cp", System.getProperty("java.class.path"), "englishtokif." + className));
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
