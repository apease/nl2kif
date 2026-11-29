package englishtokif;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;

/**
 * The permanent transcript of the translations made with the translate command (by
 * default ~/.nl2kif/transcript.txt), and the question asked after each translation:
 * whether it was right.
 *
 * Entries are appended in the test-file format of tests/nl2kif-tests.txt, so that the
 * transcript can be replayed as a test suite:
 * {@code java englishtokif.Main status sumo.grammar ~/.nl2kif/transcript.txt}. Readings
 * the user confirmed become expected translations ({@code =>}); readings judged wrong
 * become {@code !>} lines (known-wrong translations); a correction the user types becomes
 * the expected translation; an entry nobody judged has no {@code =>} line and shows as
 * unchecked.
 *
 * Major methods: {@link #record} and {@link #summary}; {@link #forTerminal} finds where to
 * ask. Used by {@link Main}'s translate command. Asking stops for the rest of the run at
 * the end of the user's input.
 */
final class Transcript {
    private final Path file;
    private final String options;
    private final Asker asker;
    private boolean asking;
    private int entries = 0, judged = 0;

    //=======================================
    /**
     * Make a transcript.
     *
     * @param file the transcript file (created, with its folder, when the first entry is written)
     * @param options the translate options to record, as test options (--tense ...,
     *        --strict, --process-types ...)
     * @param asker how to ask the user, or null not to ask
     */
    Transcript(Path file, String options, Asker asker) {
        this.file = file;
        this.options = options;
        this.asker = asker;
        this.asking = asker != null;
    }

    //=======================================
    /**
     * The default transcript file.
     *
     * @return ~/.nl2kif/transcript.txt
     */
    static Path defaultFile() {
        return Path.of(System.getProperty("user.home"), ".nl2kif", "transcript.txt");
    }

    //=======================================
    /**
     * The transcript file.
     *
     * @return its path
     */
    Path file() { return file; }

    //=======================================
    /**
     * Record one translation: ask the user (if asking) which readings, as shown and
     * numbered from 1, were correct, then append the entry. Side effects: may ask the user
     * questions; appends to the file (writing its header first if the file is new), or prints
     * an error if it cannot.
     *
     * @param sentence the sentence translated
     * @param input the user's original input, if a language model rewrote it (else null)
     * @param shown the readings shown, in the order shown
     * @return the user's verdict
     */
    Judgement record(String sentence, String input, List<Parser.Result> shown) {
        Judgement judgement = asking ? ask(shown) : Judgement.NOT_ASKED;
        entries++;
        if (judgement.asked()) judged++;
        StringBuilder sb = new StringBuilder("\n");
        sb.append("# ---- ").append(LocalDateTime.now().withNano(0)).append('\n');
        if (!options.isBlank()) sb.append("## options: ").append(options).append('\n');
        if (input != null && !input.equals(sentence)) sb.append("# input: ").append(oneLine(input)).append('\n');
        sb.append("# note: ").append(note(judgement, shown, input != null && !input.equals(sentence))).append('\n');
        if (!judgement.asked())
            for (int index = 0; index < shown.size(); index++) sb.append("# reading ").append(index + 1).append(": ").append(shown.get(index).kif).append('\n');
        sb.append(oneLine(sentence)).append('\n');
        if (judgement.asked())
            for (int index = 0; index < shown.size(); index++)
                if (!judgement.correct().contains(index + 1)) sb.append("!> ").append(shown.get(index).kif).append('\n');
        if (judgement.asked() && shown.isEmpty() && judgement.correction() == null && judgement.noneExpected()) sb.append("=> (none)\n");
        for (int index : judgement.correct()) sb.append("=> ").append(shown.get(index - 1).kif).append('\n');
        if (judgement.correction() != null) sb.append("=> ").append(judgement.correction()).append('\n');
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            boolean fresh = !Files.exists(file);
            try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                                                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                if (fresh) writer.write(HEADER);
                writer.write(sb.toString());
            }
        } catch (IOException error) {
            System.err.println("could not write the transcript " + file + ": " + error.getMessage());
        }
        return judgement;
    }

    //=======================================
    /**
     * Describe what was added, for the end of the run.
     *
     * @return the number of translations added and judged, or null if none were added
     */
    String summary() {
        return entries == 0 ? null
            : entries + (entries == 1 ? " translation" : " translations") + " added to " + file
              + (judged < entries ? " (" + judged + " judged)" : "");
    }

    //=======================================
    /**
     * Describe the verdict for the entry's note line.
     *
     * @param judgement the user's verdict
     * @param shown the readings shown
     * @param simplified whether the sentence is a language model's rewrite of the input
     * @return the description
     */
    private static String note(Judgement judgement, List<Parser.Result> shown, boolean simplified) {
        String what;
        if (!judgement.asked()) what = "not judged";
        else if (shown.isEmpty()) what = judgement.correction() != null ? "no translation; the user gave the correct one"
                                       : judgement.noneExpected() ? "no translation, which the user agreed with"
                                       : "no translation; the user expected one";
        else if (!judgement.correct().isEmpty())
            what = shown.size() == 1 ? "the user confirmed the translation"
                 : "the user confirmed reading " + join(judgement.correct()) + " of " + shown.size();
        else what = (shown.size() == 1 ? "the user marked the translation wrong" : "the user marked all " + shown.size()
                     + " readings wrong") + (judgement.correction() != null ? " and gave the correct one" : "");
        return what + (simplified ? "; the sentence is an LLM rewrite of the input" : "");
    }

    //=======================================
    /**
     * Write numbers separated by commas.
     *
     * @param numbers the numbers
     * @return the text
     */
    private static String join(List<Integer> numbers) {
        List<String> items = new ArrayList<>();
        for (int number : numbers) items.add(Integer.toString(number));
        return String.join(", ", items);
    }

    //=======================================
    /**
     * Put text on one line.
     *
     * @param text the text
     * @return the text with line breaks and the spaces around them replaced by one space
     */
    private static String oneLine(String text) { return text.replaceAll("\\s*\\R\\s*", " ").strip(); }

    // ------------------------------------------------------------------ asking

    /**
     * The user's verdict: whether they were asked, the readings (numbered from 1) they said
     * were right, a correction they typed (or null), and whether they said there should be no
     * translation.
     */
    record Judgement(boolean asked, List<Integer> correct, String correction, boolean noneExpected) {
        static final Judgement NOT_ASKED = new Judgement(false, List.of(), null, false);
    }

    //=======================================
    /**
     * Ask the user about the readings shown: for no reading, whether there should be one; for
     * one reading, whether it is correct; for several, which are. Side effect: asking stops
     * for the rest of the run at the end of input or on "quit".
     *
     * @param shown the readings shown
     * @return the verdict ({@link Judgement#NOT_ASKED} if the user skipped)
     */
    private Judgement ask(List<Parser.Result> shown) {
        try {
            if (shown.isEmpty()) {
                String reply = asker.ask("  No translation. Should there be one? [y]es / [n]o / Enter to skip: ");
                if (reply == null) return stop();
                reply = reply.strip().toLowerCase();
                if (reply.startsWith("n")) return new Judgement(true, List.of(), null, true);
                if (reply.startsWith("y")) return new Judgement(true, List.of(), correction(), false);
                return Judgement.NOT_ASKED;
            }
            if (shown.size() == 1) {
                while (true) {
                    String reply = asker.ask("  Is this translation correct? [y]es / [n]o / Enter to skip: ");
                    if (reply == null) return stop();
                    reply = reply.strip().toLowerCase();
                    if (reply.isEmpty() || reply.equals("s") || reply.equals("skip")) return Judgement.NOT_ASKED;
                    if (reply.startsWith("y")) return new Judgement(true, List.of(1), null, false);
                    if (reply.startsWith("n")) return new Judgement(true, List.of(), correction(), false);
                    if (reply.equals("q") || reply.equals("quit")) return stop();
                    asker.say("  Please answer y or n (or press Enter to skip).");
                }
            }
            while (true) {
                String reply = asker.ask("  Which translations are correct? Numbers 1-" + shown.size()
                                     + " (e.g. \"1\" or \"1 3\"), \"none\", or Enter to skip: ");
                if (reply == null) return stop();
                reply = reply.strip().toLowerCase();
                if (reply.isEmpty() || reply.equals("s") || reply.equals("skip")) return Judgement.NOT_ASKED;
                if (reply.equals("q") || reply.equals("quit")) return stop();
                if (reply.equals("none") || reply.equals("0") || reply.equals("n") || reply.equals("no"))
                    return new Judgement(true, List.of(), correction(), false);
                if (reply.equals("all") || reply.equals("a")) {
                    List<Integer> all = new ArrayList<>();
                    for (int index = 1; index <= shown.size(); index++) all.add(index);
                    return new Judgement(true, all, null, false);
                }
                TreeSet<Integer> picked = new TreeSet<>();
                boolean valid = true;
                for (String word : reply.split("[\\s,;]+")) {
                    try {
                        int number = Integer.parseInt(word);
                        if (number < 1 || number > shown.size()) { valid = false; break; }
                        picked.add(number);
                    } catch (NumberFormatException error) { valid = false; break; }
                }
                if (valid && !picked.isEmpty()) return new Judgement(true, new ArrayList<>(picked), null, false);
                asker.say("  Please give reading numbers between 1 and " + shown.size() + ", \"none\", or press Enter.");
            }
        } catch (IOException error) {
            return stop();
        }
    }

    //=======================================
    /**
     * Ask the user to type the correct SUO-KIF; a reply that cannot be read as a formula is
     * refused.
     *
     * @return the formula, or null if none was given
     * @throws IOException if the answer cannot be read
     */
    private String correction() throws IOException {
        String reply = asker.ask("  If you know the correct SUO-KIF, type it on one line (or press Enter): ");
        if (reply == null || reply.isBlank()) return null;
        String kif = reply.strip();
        try {
            KifCompare.parse(kif);
        } catch (RuntimeException error) {
            asker.say("  (not valid KIF: " + error.getMessage() + "; kept as a comment)");
            return null;
        }
        return kif;
    }

    //=======================================
    /**
     * Stop asking for the rest of the run. Side effect: tells the user so.
     *
     * @return {@link Judgement#NOT_ASKED}
     */
    private Judgement stop() {
        asking = false;                      // end of input: no more questions this run
        asker.say("  (no more questions this run; translations are still logged)");
        return Judgement.NOT_ASKED;
    }

    /**
     * Where the questions go and the answers come from.
     */
    interface Asker {
        //=======================================
        /**
         * Print a question and read the answer.
         *
         * @param prompt the question
         * @return the line typed, or null at the end of input
         * @throws IOException if the input cannot be read
         */
        String ask(String prompt) throws IOException;

        //=======================================
        /**
         * Print a line to the user.
         *
         * @param line the line
         */
        void say(String line);
    }

    /**
     * An asker on a reader and a stream: the console, or the terminal /dev/tty when standard
     * input is redirected.
     */
    static final class StreamAsker implements Asker {
        private final BufferedReader in;
        private final PrintStream out;

        //=======================================
        /**
         * Make an asker on a reader and a stream.
         *
         * @param in where the answers are read from
         * @param out where the questions are printed
         */
        StreamAsker(BufferedReader in, PrintStream out) { this.in = in; this.out = out; }

        //=======================================
        /**
         * Print a question and read the answer.
         *
         * @param prompt the question
         * @return the line typed, or null at the end of input
         * @throws IOException if the input cannot be read
         */
        @Override public String ask(String prompt) throws IOException {
            out.print(prompt);
            out.flush();
            return in.readLine();
        }

        //=======================================
        /**
         * Print a line to the user.
         *
         * @param line the line
         */
        @Override public void say(String line) { out.println(line); out.flush(); }
    }

    //=======================================
    /**
     * Find an asker for this terminal: the console when standard input is one (sharing its
     * reader with the sentence input), else the controlling terminal /dev/tty, so that
     * questions still reach the user when sentences are piped in.
     *
     * @param stdin the reader of standard input
     * @return the asker, or null when there is no terminal (a script or a pipe)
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
        } catch (IOException | SecurityException error) {
            // no controlling terminal
        }
        return null;
    }

    //=======================================
    /**
     * Decide whether standard input and output are a terminal (from Java 22, a console alone
     * no longer says so).
     *
     * @return true for a terminal
     */
    static boolean stdinIsTerminal() {
        Console console = System.console();
        if (console == null) return false;
        try {
            return (Boolean) Console.class.getMethod("isTerminal").invoke(console);
        } catch (ReflectiveOperationException error) {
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

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("Transcript class: the permanent record of translations and the user's verdicts");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  f - print the default transcript file");
        System.out.println("  r <file> \"<sentence>\" \"<formula>\"... - add an entry with the given readings, not judged");
        System.out.println("  a <file> \"<sentence>\" \"<formula>\"... - the same, asking which are correct");
        System.out.println("      (the answers are read from standard input)");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option, the file, the sentence and its readings; no arguments or -h
     *         prints the help
     */
    public static void main(String[] args) {

        if (args == null || args.length < 1 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        if (args[0].equals("-f")) {
            System.out.println(defaultFile());
            return;
        }
        if (args.length < 3 || !(args[0].equals("-r") || args[0].equals("-a"))) {
            showHelp();
            return;
        }
        List<Parser.Result> shown = new ArrayList<>();
        for (int index = 3; index < args.length; index++) shown.add(new Parser.Result(args[index], 0, List.of()));
        Asker asker = args[0].equals("-a")       // the answers come from standard input, typed or not
            ? new StreamAsker(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), System.out) : null;
        Transcript transcript = new Transcript(Path.of(args[1]), "", asker);
        transcript.record(args[2], null, shown);
        System.out.println(transcript.summary());
    }
}
