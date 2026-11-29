package englishtokif;

import java.io.PrintStream;
import java.util.function.Supplier;

/**
 * Progress reporting: a spinner for anything that takes more than a moment, and messages
 * at four levels of detail ("verbosity"), all on standard error.
 *
 * <pre>
 *   0  (default) the usual messages; a spinner once an operation has run for about a second
 *   1  + how long each step took (grammar loading, each sentence, each sigma-rs or language
 *        model call) and which reading was chosen and why
 *   2  + details: the commands run, the readings considered with their scores, question
 *        rewrites, ProcessTypes rejections as they happen
 *   3  + everything: the text sent to and received from the language model and sigma-rs
 * </pre>
 *
 * The spinner is drawn only when standard error is probably a terminal; in a pipe or a log
 * file, a long operation is reported once, as a line, instead. Setting the environment
 * variable NL2KIF_NO_SPINNER=1 turns it off.
 *
 * Major methods: {@link #parseArgs} (the -v options), {@link #log}, {@link #start} and
 * {@link #run} (an operation under the spinner, as a {@link Task}). Used by every class
 * that does something slow. The verbosity and the operation being shown are global state,
 * shared by all threads.
 */
public final class Progress {
    //=======================================
    /**
     * Not used: the class has only static members.
     */
    private Progress() {}

    private static int verbosity = 0;
    private static final Object LOCK = new Object();
    private static final boolean TERMINAL = System.console() != null
        && !"dumb".equals(System.getenv("TERM")) && System.getenv("NL2KIF_NO_SPINNER") == null;
    private static final long DELAY_MS = 1000;
    private static Task current;              // the operation the spinner shows (outermost wins)
    private static int lineLength = 0;        // characters of the spinner line now on screen

    //=======================================
    /**
     * The current verbosity.
     *
     * @return 0 to 3
     */
    public static int verbosity() { return verbosity; }

    //=======================================
    /**
     * Set the verbosity. Side effect: changes the global level for all later messages.
     *
     * @param value the level; values outside 0 to 3 are moved to the nearest of them
     */
    public static void verbosity(int value) { verbosity = Math.max(0, Math.min(3, value)); }

    //=======================================
    /**
     * Take the verbosity options -v, -vv, -vvv, --verbose, --verbosity N and -v N out of a
     * command line, setting the verbosity. The value after --sigma-arg is passed on untouched,
     * even if it is "-v". Side effect: sets the verbosity.
     *
     * @param args the command line
     * @return the other arguments, in order
     */
    public static String[] parseArgs(String[] args) {
        java.util.List<String> rest = new java.util.ArrayList<>();
        for (int index = 0; index < args.length; index++) {
            String arg = args[index];
            if (arg.equals("--sigma-arg") && index + 1 < args.length) {      // its value is sigma-rs's, even "-v"
                rest.add(arg); rest.add(args[++index]); continue;
            }
            if (arg.equals("--verbosity") || arg.equals("--verbose") && index + 1 < args.length && args[index + 1].matches("\\d")) {
                verbosity(Integer.parseInt(args[++index]));
            } else if (arg.startsWith("--verbosity=")) {
                verbosity(Integer.parseInt(arg.substring(12)));
            } else if (arg.equals("-v") && index + 1 < args.length && args[index + 1].matches("[0-3]")) {
                verbosity(Integer.parseInt(args[++index]));
            } else if (arg.matches("-v{1,3}")) {
                verbosity(arg.length() - 1);
            } else if (arg.equals("--verbose")) {
                verbosity(1);
            } else rest.add(arg);
        }
        return rest.toArray(new String[0]);
    }

    //=======================================
    /**
     * Print a message if the verbosity is at least its level, clearing the spinner line first.
     * Messages above level 0 are indented. Side effect: writes to standard error.
     *
     * @param level 0 to 3
     * @param message the message
     */
    public static void log(int level, String message) {
        if (verbosity < level) return;
        synchronized (LOCK) {
            clearSpinner();
            System.err.println(level == 0 ? message : "  " + message);
            System.err.flush();
        }
    }

    //=======================================
    /**
     * Print a line of program output without tearing the spinner line, for output written
     * while an operation runs. Side effect: writes to the stream.
     *
     * @param out the stream
     * @param text the line
     */
    public static void println(PrintStream out, String text) {
        synchronized (LOCK) {
            clearSpinner();
            out.println(text);
            out.flush();
        }
    }

    //=======================================
    /**
     * Run an operation under the spinner and report its time at verbosity 1.
     *
     * @param label what the spinner says
     * @param work the operation
     * @param <T> the type of the operation's result
     * @return the operation's result
     */
    public static <T> T run(String label, Supplier<T> work) {
        try (Task task = start(label)) {
            return work.get();
        }
    }

    //=======================================
    /**
     * Start an operation. On the main thread, the outermost operation gets the spinner, which
     * starts after about a second; a nested operation is shown beside its label. Operations on
     * other threads (background checks) get no spinner. Side effects: may start the spinner
     * thread; logs the start at verbosity 2.
     *
     * @param label what the spinner says
     * @return the operation, to be closed when it is done (with try-with-resources)
     */
    public static Task start(String label) {
        Task task = new Task(label);
        if (!Thread.currentThread().getName().equals("main")) {   // background work (chat's checks): no spinner
            task.background = true;
            if (verbosity >= 2) log(2, "> (background) " + label);
            return task;
        }
        synchronized (LOCK) {
            if (current == null) {
                current = task;
                task.spinning = true;
                Thread spinner = new Thread(task::spin, "nl2kif-spinner");
                spinner.setDaemon(true);
                spinner.start();
            } else {
                task.parent = current;
                current.detail = label;               // a nested step shows beside the outer label
            }
        }
        if (verbosity >= 2) log(2, "> " + label);
        return task;
    }

    /**
     * A running operation: its label, its start time, and what the spinner shows beside it.
     * Closing it stops the spinner (for the outermost operation) and reports the time taken
     * at verbosity 1.
     */
    public static final class Task implements AutoCloseable {
        final String label;
        final long start = System.nanoTime();
        volatile boolean done = false, spinning = false, background = false;
        volatile String detail;
        Task parent;

        //=======================================
        /**
         * Make an operation that starts now.
         *
         * @param label what the spinner says
         */
        Task(String label) { this.label = label; }

        //=======================================
        /**
         * Change what the spinner says beside the label, such as "sentence 12 of 80".
         *
         * @param detail the text
         */
        public void update(String detail) { this.detail = detail; }

        //=======================================
        /**
         * The time since the operation started.
         *
         * @return the time, in seconds
         */
        public double seconds() { return (System.nanoTime() - start) / 1e9; }

        //=======================================
        /**
         * The spinner thread's loop: after a delay, redraw the spinner line until the operation is
         * done, or, when standard error is not a terminal, announce the operation once. Side
         * effect: writes to standard error.
         */
        private void spin() {
            final char[] frames = {'|', '/', '-', '\\'};
            int frame = 0;
            boolean announced = false;
            try {
                Thread.sleep(DELAY_MS);
                while (!done) {
                    synchronized (LOCK) {
                        if (done) break;
                        String suffix = detail == null ? "" : " - " + detail;
                        String line = "  [" + frames[frame++ % frames.length] + "] " + label + suffix
                                      + String.format(" (%.0f s)", seconds());
                        if (TERMINAL) {
                            if (line.length() > 110) line = line.substring(0, 107) + "...";
                            System.err.print("\r" + line + " ".repeat(Math.max(0, lineLength - line.length())));
                            lineLength = line.length();
                            System.err.flush();
                        } else if (!announced && verbosity < 2) {      // at 2+ the start was already logged
                            System.err.println("  " + label + "...");
                            announced = true;
                        }
                    }
                    Thread.sleep(TERMINAL ? 150 : 5000);
                }
            } catch (InterruptedException ignored) {
                // done
            }
        }

        //=======================================
        /**
         * End the operation: stop its spinner or remove its label from the outer operation's, and
         * report the time taken at verbosity 1. Side effect: writes to standard error.
         */
        @Override public void close() {
            done = true;
            synchronized (LOCK) {
                if (current == this) { clearSpinner(); current = null; }
                else if (parent != null && parent.detail != null && parent.detail.equals(label)) parent.detail = null;
            }
            if (verbosity >= 1 && !(background && verbosity < 2))
                log(1, String.format("%s%s: %s", background ? "(background) " : "", label, time(seconds())));
        }
    }

    //=======================================
    /**
     * Write a duration for the messages.
     *
     * @param value the duration in seconds
     * @return "N ms" below a second, "N.N s" below a minute, else "N min NN s"
     */
    static String time(double value) {
        if (value < 1) return String.format("%.0f ms", value * 1000);
        if (value < 60) return String.format("%.1f s", value);
        return String.format("%d min %02d s", (int) value / 60, (int) value % 60);
    }

    //=======================================
    /**
     * Erase the spinner line from the terminal. Side effect: writes to standard error.
     */
    private static void clearSpinner() {
        if (lineLength > 0 && TERMINAL) {
            System.err.print("\r" + " ".repeat(lineLength) + "\r");
            System.err.flush();
        }
        lineLength = 0;
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("Progress class: progress messages and the spinner on standard error");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  s <seconds> - run an operation that waits for the given time, under the spinner");
        System.out.println("  t <seconds> - print a duration as the messages show it");
        System.out.println("  l <level> \"<message>\" - print the message if the verbosity (set with -v,");
        System.out.println("      -vv or -vvv before the option) is at least the level");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the verbosity options, then the option and its arguments; no option or -h
     *         prints the help
     */
    public static void main(String[] args) {

        String[] rest = parseArgs(args == null ? new String[0] : args);
        if (rest.length < 2 || rest[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (rest[0]) {
            case "-s" -> {
                long millis = (long) (Double.parseDouble(rest[1]) * 1000);
                run("waiting " + rest[1] + " s", () -> {
                    try { Thread.sleep(millis); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                    return null;
                });
                System.out.println("done");
            }
            case "-t" -> System.out.println(time(Double.parseDouble(rest[1])));
            case "-l" -> { if (rest.length > 2) log(Integer.parseInt(rest[1]), rest[2]); else showHelp(); }
            default -> showHelp();
        }
    }
}
