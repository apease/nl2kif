package englishtokif;

import java.io.PrintStream;
import java.util.function.Supplier;

/**
 * Progress reporting: a spinner for anything that takes more than a moment,
 * and messages at four levels of verbosity, all on standard error.
 *
 * <pre>
 *   0  (default) the usual messages; a spinner once an operation has run for about a second
 *   1  + how long each step took (grammar loading, each sentence, each sigma-rs or LLM call)
 *        and which reading was chosen and why
 *   2  + details: the commands run, readings considered with their scores, question rewrites,
 *        ProcessTypes rejections as they happen
 *   3  + everything: the text sent to and received from the LLM and sigma-rs
 * </pre>
 *
 * The spinner is drawn only when standard error is likely a terminal; in a
 * pipe or a log file, a long operation is reported once, as a line, instead.
 * Set NL2KIF_NO_SPINNER=1 to turn it off.
 */
public final class Progress {
    private Progress() {}

    private static int verbosity = 0;
    private static final Object LOCK = new Object();
    private static final boolean TERMINAL = System.console() != null
        && !"dumb".equals(System.getenv("TERM")) && System.getenv("NL2KIF_NO_SPINNER") == null;
    private static final long DELAY_MS = 1000;
    private static Task current;              // the operation the spinner shows (outermost wins)
    private static int lineLength = 0;        // characters of the spinner line now on screen

    public static int verbosity() { return verbosity; }
    public static void verbosity(int v) { verbosity = Math.max(0, Math.min(3, v)); }

    /**
     * Take -v, -vv, -vvv, --verbose, --verbosity N and -v N out of the
     * arguments, setting the verbosity; returns the rest.
     */
    public static String[] parseArgs(String[] args) {
        java.util.List<String> rest = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--sigma-arg") && i + 1 < args.length) {      // its value is sigma-rs's, even "-v"
                rest.add(a); rest.add(args[++i]); continue;
            }
            if (a.equals("--verbosity") || a.equals("--verbose") && i + 1 < args.length && args[i + 1].matches("\\d")) {
                verbosity(Integer.parseInt(args[++i]));
            } else if (a.startsWith("--verbosity=")) {
                verbosity(Integer.parseInt(a.substring(12)));
            } else if (a.equals("-v") && i + 1 < args.length && args[i + 1].matches("[0-3]")) {
                verbosity(Integer.parseInt(args[++i]));
            } else if (a.matches("-v{1,3}")) {
                verbosity(a.length() - 1);
            } else if (a.equals("--verbose")) {
                verbosity(1);
            } else rest.add(a);
        }
        return rest.toArray(new String[0]);
    }

    /** A message shown at the given verbosity or above. */
    public static void log(int level, String message) {
        if (verbosity < level) return;
        synchronized (LOCK) {
            clearSpinner();
            System.err.println(level == 0 ? message : "  " + message);
            System.err.flush();
        }
    }

    /** Print to a stream without tearing the spinner line (for program output while an operation runs). */
    public static void println(PrintStream out, String text) {
        synchronized (LOCK) {
            clearSpinner();
            out.println(text);
            out.flush();
        }
    }

    /** Run an operation under a spinner, and report its time at verbosity 1. */
    public static <T> T run(String label, Supplier<T> work) {
        try (Task t = start(label)) {
            return work.get();
        }
    }

    /** Start an operation; close the returned task when it is done (try-with-resources). */
    public static Task start(String label) {
        Task t = new Task(label);
        if (!Thread.currentThread().getName().equals("main")) {   // background work (chat's checks): no spinner
            t.background = true;
            if (verbosity >= 2) log(2, "> (background) " + label);
            return t;
        }
        synchronized (LOCK) {
            if (current == null) {
                current = t;
                t.spinning = true;
                Thread th = new Thread(t::spin, "nl2kif-spinner");
                th.setDaemon(true);
                th.start();
            } else {
                t.parent = current;
                current.detail = label;               // a nested step shows beside the outer label
            }
        }
        if (verbosity >= 2) log(2, "> " + label);
        return t;
    }

    /** A running operation. */
    public static final class Task implements AutoCloseable {
        final String label;
        final long start = System.nanoTime();
        volatile boolean done = false, spinning = false, background = false;
        volatile String detail;
        Task parent;

        Task(String label) { this.label = label; }

        /** Change what the spinner says (e.g. "sentence 12 of 80"). */
        public void update(String detail) { this.detail = detail; }

        public double seconds() { return (System.nanoTime() - start) / 1e9; }

        private void spin() {
            final char[] frames = {'|', '/', '-', '\\'};
            int f = 0;
            boolean announced = false;
            try {
                Thread.sleep(DELAY_MS);
                while (!done) {
                    synchronized (LOCK) {
                        if (done) break;
                        String d = detail == null ? "" : " - " + detail;
                        String line = "  [" + frames[f++ % frames.length] + "] " + label + d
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

    static String time(double s) {
        if (s < 1) return String.format("%.0f ms", s * 1000);
        if (s < 60) return String.format("%.1f s", s);
        return String.format("%d min %02d s", (int) s / 60, (int) s % 60);
    }

    private static void clearSpinner() {
        if (lineLength > 0 && TERMINAL) {
            System.err.print("\r" + " ".repeat(lineLength) + "\r");
            System.err.flush();
        }
        lineLength = 0;
    }
}
