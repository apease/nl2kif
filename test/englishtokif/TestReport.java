package englishtokif;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;

/**
 * Runs the unit tests and reports the results: a line for each test as it ends (PASS or
 * FAIL, with its time), then a table of the passes and failures of each class, the
 * details of each failure, and the totals. run-tests.sh runs it.
 *
 * <p>The tests run are the classes NAMETest of the test folder, one for each class of
 * src/englishtokif. A class of the source with no test class is reported as missing, and
 * counts as a failure.</p>
 */
public final class TestReport {

    /** The counts of one test class. */
    private static final class Tally {
        int passed, failed, ignored;
        long millis;
    }

    private TestReport() {}

    //=======================================
    /**
     * Print the command line interface.
     */
    public static void showHelp() {

        System.out.println("TestReport class: run the unit tests and report the results");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  a <srcDir> <testDir> - run the test class of every class of srcDir (the default:");
        System.out.println("      src/englishtokif test/englishtokif)");
        System.out.println("  c <Class>... - run the tests of the given classes only (Parser, Main ...)");
    }

    //=======================================
    /**
     * Run the command line interface: see {@link #showHelp}. The process ends with status 0
     * if every test passed, else 1.
     *
     * @param args the option and its arguments; no arguments runs every test
     * @throws Exception if a folder cannot be read or a test class loaded
     */
    public static void main(String[] args) throws Exception {

        if (args.length > 0 && args[0].equals("-h")) {
            showHelp();
            return;
        }
        List<String> names;
        List<String> missing = new ArrayList<>();
        if (args.length > 0 && args[0].equals("-c")) {
            names = List.of(args).subList(1, args.length);
        } else {
            Path src = Path.of(args.length > 2 && args[0].equals("-a") ? args[1] : "src/englishtokif");
            Path test = Path.of(args.length > 2 && args[0].equals("-a") ? args[2] : "test/englishtokif");
            names = classesOf(src);
            for (String name : names)
                if (!Files.exists(test.resolve(name + "Test.java"))) missing.add(name);
            names = new ArrayList<>(names);
            names.removeAll(missing);
        }
        System.exit(run(names, missing) ? 0 : 1);
    }

    //=======================================
    /**
     * The classes of a source folder: its .java files other than package-info.java.
     *
     * @param src the folder
     * @return the class names, sorted
     * @throws IOException if the folder cannot be read
     */
    static List<String> classesOf(Path src) throws IOException {
        try (Stream<Path> files = Files.list(src)) {
            return files.map(file -> file.getFileName().toString())
                        .filter(name -> name.endsWith(".java") && !name.equals("package-info.java"))
                        .map(name -> name.substring(0, name.length() - 5)).sorted().toList();
        }
    }

    //=======================================
    /**
     * Run the test classes of some classes and print the report. Side effect: prints to
     * standard output.
     *
     * @param names the classes whose test classes are run
     * @param missing classes with no test class, reported as failures
     * @return true if every test passed and none is missing
     * @throws ClassNotFoundException if a test class cannot be loaded
     */
    static boolean run(List<String> names, List<String> missing) throws ClassNotFoundException {
        Map<String, Tally> tallies = new LinkedHashMap<>();
        List<Class<?>> classes = new ArrayList<>();
        for (String name : names) {
            classes.add(Class.forName("englishtokif." + name + "Test"));
            tallies.put(name + "Test", new Tally());
        }
        JUnitCore core = new JUnitCore();
        core.addListener(new Listener(tallies));
        Result result = core.run(classes.toArray(new Class<?>[0]));
        printSummary(tallies, missing);
        printFailures(result.getFailures());
        int total = result.getRunCount(), failed = result.getFailureCount();
        System.out.printf("%n%d tests, %d passed, %d failed, %d ignored, in %.1f s%n",
                          total, total - failed, failed, result.getIgnoreCount(), result.getRunTime() / 1000.0);
        if (!missing.isEmpty()) System.out.println("classes with no test class: " + String.join(", ", missing));
        boolean ok = result.wasSuccessful() && missing.isEmpty();
        System.out.println(ok ? "ALL TESTS PASSED" : "SOME TESTS FAILED");
        return ok;
    }

    //=======================================
    /**
     * Print the table of each test class's counts.
     *
     * @param tallies the counts, by test class
     * @param missing classes with no test class
     */
    private static void printSummary(Map<String, Tally> tallies, List<String> missing) {
        System.out.printf("%n%-22s %6s %6s %6s %8s%n", "test class", "passed", "failed", "ignored", "time");
        for (Map.Entry<String, Tally> entry : tallies.entrySet()) {
            Tally tally = entry.getValue();
            System.out.printf("%-22s %6d %6d %6d %7.1fs%s%n", entry.getKey(), tally.passed, tally.failed, tally.ignored,
                              tally.millis / 1000.0, tally.failed > 0 ? "  <-- FAILED" : "");
        }
        for (String name : missing) System.out.printf("%-22s %6s %6s %6s %8s  <-- MISSING%n", name + "Test", "-", "-", "-", "-");
    }

    //=======================================
    /**
     * Print each failure: the test, the message and where it failed in the test.
     *
     * @param failures the failures
     */
    private static void printFailures(List<Failure> failures) {
        if (failures.isEmpty()) return;
        System.out.println("\nFailures:");
        int count = 0;
        for (Failure failure : failures) {
            System.out.println("\n" + (++count) + ") " + failure.getTestHeader());
            System.out.println("   " + String.valueOf(failure.getMessage()).replace("\n", "\n   "));
            for (StackTraceElement element : failure.getException().getStackTrace())
                if (element.getClassName().endsWith("Test")) {
                    System.out.println("   at " + element);
                    break;
                }
        }
    }

    /** Prints a line for each test as it ends, and counts the results by test class. */
    private static final class Listener extends RunListener {
        private final Map<String, Tally> tallies;
        private final Map<Description, Long> started = new LinkedHashMap<>();
        private final java.util.Set<Description> failedTests = new java.util.HashSet<>();

        //=======================================
        /**
         * Make a listener.
         *
         * @param tallies the counts, by test class (side effect: updated as tests end)
         */
        Listener(Map<String, Tally> tallies) { this.tallies = tallies; }

        //=======================================
        /**
         * The counts of a test's class.
         *
         * @param description the test
         * @return the counts
         */
        private Tally tally(Description description) {
            String name = description.getTestClass() == null ? "?" : description.getTestClass().getSimpleName();
            return tallies.computeIfAbsent(name, unused -> new Tally());
        }

        //=======================================
        /**
         * Note when a test starts.
         *
         * @param description the test
         */
        @Override public void testStarted(Description description) { started.put(description, System.currentTimeMillis()); }

        //=======================================
        /**
         * Note a failed test.
         *
         * @param failure the failure
         */
        @Override public void testFailure(Failure failure) { failedTests.add(failure.getDescription()); }

        //=======================================
        /**
         * Count an ignored test.
         *
         * @param description the test
         */
        @Override public void testIgnored(Description description) {
            tally(description).ignored++;
            System.out.println("SKIP " + description.getTestClass().getSimpleName() + "." + description.getMethodName());
        }

        //=======================================
        /**
         * Count a finished test and print its line.
         *
         * @param description the test
         */
        @Override public void testFinished(Description description) {
            long millis = System.currentTimeMillis() - started.getOrDefault(description, System.currentTimeMillis());
            Tally tally = tally(description);
            tally.millis += millis;
            boolean failed = failedTests.contains(description);
            if (failed) tally.failed++; else tally.passed++;
            System.out.printf("%s %-50s %6.2fs%n", failed ? "FAIL" : "PASS",
                              description.getTestClass().getSimpleName() + "." + description.getMethodName(), millis / 1000.0);
        }
    }
}
