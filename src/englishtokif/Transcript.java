package englishtokif;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;

/**
 * The permanent transcript of command-line translations, by default
 * ~/.nl2kif/transcript.txt, and the question after each translation of
 * whether it was right.
 *
 * Entries are appended in the test-file format of tests/nl2kif-tests.txt, so
 * the transcript can be replayed as a test suite:
 * {@code java englishtokif.Main status sumo.grammar ~/.nl2kif/transcript.txt}.
 * Readings the user confirmed become expected translations ({@code =>});
 * readings judged wrong become {@code !>} lines (known-wrong translations); a correction the user
 * types becomes the expected translation; an entry nobody judged has no
 * {@code =>} line and shows as unchecked.
 */
final class Transcript {
    private final Path file;
    private final String options;
    private final Asker asker;
    private boolean asking;
    private int entries = 0, judged = 0;

    /**
     * @param file    the transcript (created with its directory if needed)
     * @param options the translate options to record, as test options (--tense ..., --strict, --process-types ...)
     * @param asker   how to ask the user, or null not to ask
     */
    Transcript(Path file, String options, Asker asker) {
        this.file = file;
        this.options = options;
        this.asker = asker;
        this.asking = asker != null;
    }

    static Path defaultFile() {
        return Path.of(System.getProperty("user.home"), ".nl2kif", "transcript.txt");
    }

    Path file() { return file; }

    /**
     * Record one translation: ask the user which readings (as shown, numbered
     * from 1) were correct, then append the entry.
     *
     * @param sentence the sentence translated
     * @param input    the user's original input, if an LLM rewrote it (else null)
     * @param shown    the readings shown, in the order shown
     */
    /** Record one translation, asking the user about it if asking; returns their judgement. */
    Judgement record(String sentence, String input, List<Parser.Result> shown) {
        Judgement j = asking ? ask(shown) : Judgement.NOT_ASKED;
        entries++;
        if (j.asked()) judged++;
        StringBuilder sb = new StringBuilder("\n");
        sb.append("# ---- ").append(LocalDateTime.now().withNano(0)).append('\n');
        if (!options.isBlank()) sb.append("## options: ").append(options).append('\n');
        if (input != null && !input.equals(sentence)) sb.append("# input: ").append(oneLine(input)).append('\n');
        sb.append("# note: ").append(note(j, shown, input != null && !input.equals(sentence))).append('\n');
        if (!j.asked())
            for (int i = 0; i < shown.size(); i++) sb.append("# reading ").append(i + 1).append(": ").append(shown.get(i).kif).append('\n');
        sb.append(oneLine(sentence)).append('\n');
        if (j.asked())
            for (int i = 0; i < shown.size(); i++)
                if (!j.correct().contains(i + 1)) sb.append("!> ").append(shown.get(i).kif).append('\n');
        if (j.asked() && shown.isEmpty() && j.correction() == null && j.noneExpected()) sb.append("=> (none)\n");
        for (int i : j.correct()) sb.append("=> ").append(shown.get(i - 1).kif).append('\n');
        if (j.correction() != null) sb.append("=> ").append(j.correction()).append('\n');
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            boolean fresh = !Files.exists(file);
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                                                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                if (fresh) w.write(HEADER);
                w.write(sb.toString());
            }
        } catch (IOException e) {
            System.err.println("could not write the transcript " + file + ": " + e.getMessage());
        }
        return j;
    }

    /** A summary for the end of the run. */
    String summary() {
        return entries == 0 ? null
            : entries + (entries == 1 ? " translation" : " translations") + " added to " + file
              + (judged < entries ? " (" + judged + " judged)" : "");
    }

    private static String note(Judgement j, List<Parser.Result> shown, boolean simplified) {
        String what;
        if (!j.asked()) what = "not judged";
        else if (shown.isEmpty()) what = j.correction() != null ? "no translation; the user gave the correct one"
                                       : j.noneExpected() ? "no translation, which the user agreed with"
                                       : "no translation; the user expected one";
        else if (!j.correct().isEmpty())
            what = shown.size() == 1 ? "the user confirmed the translation"
                 : "the user confirmed reading " + join(j.correct()) + " of " + shown.size();
        else what = (shown.size() == 1 ? "the user marked the translation wrong" : "the user marked all " + shown.size()
                     + " readings wrong") + (j.correction() != null ? " and gave the correct one" : "");
        return what + (simplified ? "; the sentence is an LLM rewrite of the input" : "");
    }

    private static String join(List<Integer> ns) {
        List<String> s = new ArrayList<>();
        for (int n : ns) s.add(Integer.toString(n));
        return String.join(", ", s);
    }

    private static String oneLine(String s) { return s.replaceAll("\\s*\\R\\s*", " ").strip(); }

    // ------------------------------------------------------------------ asking

    /** The user's verdict: the readings (1-based) they said were right, a typed correction, or no verdict. */
    record Judgement(boolean asked, List<Integer> correct, String correction, boolean noneExpected) {
        static final Judgement NOT_ASKED = new Judgement(false, List.of(), null, false);
    }

    private Judgement ask(List<Parser.Result> shown) {
        try {
            if (shown.isEmpty()) {
                String a = asker.ask("  No translation. Should there be one? [y]es / [n]o / Enter to skip: ");
                if (a == null) return stop();
                a = a.strip().toLowerCase();
                if (a.startsWith("n")) return new Judgement(true, List.of(), null, true);
                if (a.startsWith("y")) return new Judgement(true, List.of(), correction(), false);
                return Judgement.NOT_ASKED;
            }
            if (shown.size() == 1) {
                while (true) {
                    String a = asker.ask("  Is this translation correct? [y]es / [n]o / Enter to skip: ");
                    if (a == null) return stop();
                    a = a.strip().toLowerCase();
                    if (a.isEmpty() || a.equals("s") || a.equals("skip")) return Judgement.NOT_ASKED;
                    if (a.startsWith("y")) return new Judgement(true, List.of(1), null, false);
                    if (a.startsWith("n")) return new Judgement(true, List.of(), correction(), false);
                    if (a.equals("q") || a.equals("quit")) return stop();
                    asker.say("  Please answer y or n (or press Enter to skip).");
                }
            }
            while (true) {
                String a = asker.ask("  Which translations are correct? Numbers 1-" + shown.size()
                                     + " (e.g. \"1\" or \"1 3\"), \"none\", or Enter to skip: ");
                if (a == null) return stop();
                a = a.strip().toLowerCase();
                if (a.isEmpty() || a.equals("s") || a.equals("skip")) return Judgement.NOT_ASKED;
                if (a.equals("q") || a.equals("quit")) return stop();
                if (a.equals("none") || a.equals("0") || a.equals("n") || a.equals("no"))
                    return new Judgement(true, List.of(), correction(), false);
                if (a.equals("all") || a.equals("a")) {
                    List<Integer> all = new ArrayList<>();
                    for (int i = 1; i <= shown.size(); i++) all.add(i);
                    return new Judgement(true, all, null, false);
                }
                TreeSet<Integer> picked = new TreeSet<>();
                boolean ok = true;
                for (String tok : a.split("[\\s,;]+")) {
                    try {
                        int n = Integer.parseInt(tok);
                        if (n < 1 || n > shown.size()) { ok = false; break; }
                        picked.add(n);
                    } catch (NumberFormatException e) { ok = false; break; }
                }
                if (ok && !picked.isEmpty()) return new Judgement(true, new ArrayList<>(picked), null, false);
                asker.say("  Please give reading numbers between 1 and " + shown.size() + ", \"none\", or press Enter.");
            }
        } catch (IOException e) {
            return stop();
        }
    }

    /** Optional: the correct translation, typed by the user. */
    private String correction() throws IOException {
        String a = asker.ask("  If you know the correct SUO-KIF, type it on one line (or press Enter): ");
        if (a == null || a.isBlank()) return null;
        String k = a.strip();
        try {
            KifCompare.parse(k);
        } catch (RuntimeException e) {
            asker.say("  (not valid KIF: " + e.getMessage() + "; kept as a comment)");
            return null;
        }
        return k;
    }

    private Judgement stop() {
        asking = false;                      // end of input: no more questions this run
        asker.say("  (no more questions this run; translations are still logged)");
        return Judgement.NOT_ASKED;
    }

    /** Where questions go and answers come from. */
    interface Asker {
        /** Print the prompt and read one line; null at end of input. */
        String ask(String prompt) throws IOException;
        void say(String line);
    }

    /** Questions and answers on a reader/writer pair: the console, or /dev/tty when stdin is redirected. */
    static final class StreamAsker implements Asker {
        private final BufferedReader in;
        private final PrintStream out;
        StreamAsker(BufferedReader in, PrintStream out) { this.in = in; this.out = out; }
        @Override public String ask(String prompt) throws IOException {
            out.print(prompt);
            out.flush();
            return in.readLine();
        }
        @Override public void say(String line) { out.println(line); out.flush(); }
    }

    /**
     * An asker for this terminal: the console when standard input is one
     * (sharing its reader with the sentence input), else the controlling
     * terminal /dev/tty, so questions still reach the user when sentences are
     * piped in; null when there is no terminal (a script or a pipe).
     */
    static Asker forTerminal(BufferedReader stdin) {
        if (stdinIsTerminal()) return new StreamAsker(stdin, System.out);
        try {
            File tty = new File("/dev/tty");
            if (tty.exists() && tty.canRead()) {
                BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(tty), StandardCharsets.UTF_8));
                PrintStream out = new PrintStream(new FileOutputStream(tty), true, StandardCharsets.UTF_8);
                return new StreamAsker(in, out);
            }
        } catch (IOException | SecurityException e) {
            // no controlling terminal
        }
        return null;
    }

    /** Is standard input (and output) a terminal? From Java 22, System.console() alone no longer says. */
    static boolean stdinIsTerminal() {
        Console c = System.console();
        if (c == null) return false;
        try {
            return (Boolean) Console.class.getMethod("isTerminal").invoke(c);
        } catch (ReflectiveOperationException e) {
            return true;                 // Java 21 and earlier: a console means a terminal
        }
    }

    private static final String HEADER = """
        # NL2KIF transcript: every sentence translated with the "translate" command, and
        # whether the user said the translation was correct. It is in the test-file format
        # of tests/nl2kif-tests.txt, so it can be replayed as a test suite:
        #   java englishtokif.Main status sumo.grammar ~/.nl2kif/transcript.txt
        # "=>" lines are translations the user confirmed (or typed in); "!>" lines are
        # translations the user said were wrong; an entry with neither was not judged.
        """;
}
