package englishtokif;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

/**
 * A .kif file of translations (translate --kif-out FILE): each original sentence as a
 * comment, then its SUO-KIF, or comments saying why there is none. A sentence that the
 * large language model simplified, a reading that invents new terms, one that fails the
 * sigma-rs checks, and the rejections by the ProcessTypes sheet are noted too. Only
 * formulas that are safe to load are left uncommented: a reading with sigma-rs errors and
 * the conjecture of a question are written as comments.
 *
 * Use: {@link #begin} for each sentence, then {@link #translated}, {@link #untranslated},
 * {@link #question} or {@link #note}, and {@link #close} at the end, which writes the
 * {@link #summary}. Used by {@link Main}'s translate command; reads {@link Parser.Result}
 * and {@link SigmaRs.Validation} values.
 */
final class KifOut implements AutoCloseable {
    private final Path file;
    private final PrintWriter out;
    private String original;                 // the sentence being translated, as in the source
    private int sentences, translated, failed, questions, withNewTerms, formulas, simplified;
    /** What happened to the current sentence's parts: one translated, one failed. */
    private boolean partOk, partFailed;

    //=======================================
    /**
     * Create the file and write its header. Side effect: creates the file's folder if needed
     * and replaces any existing file.
     *
     * @param file the .kif file to write
     * @param source where the sentences come from, for the header (may be null)
     * @param settings the translation settings, for the header (may be null)
     * @throws IOException if the file cannot be created
     */
    KifOut(Path file, String source, String settings) throws IOException {
        this.file = file;
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        out = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8));
        out.println("; SUO-KIF translations made by nl2kif " + Main.VERSION + ", " + LocalDateTime.now().withNano(0));
        if (source != null && !source.isBlank()) out.println("; source: " + oneLine(source));
        if (settings != null && !settings.isBlank()) out.println("; settings: " + oneLine(settings));
        out.println("; Each sentence is given as a comment, followed by its translation, or by comments");
        out.println("; saying why it has none. Lines beginning with ';' are comments.");
        out.println();
    }

    //=======================================
    /**
     * The file being written.
     *
     * @return the path of the .kif file
     */
    Path file() { return file; }

    //=======================================
    /**
     * Start a sentence of the source: count the previous one and write the new one as a
     * comment. Side effect: writes to the file.
     *
     * @param originalSentence the sentence as it is in the source
     * @param text what NL2KIF is given, which may be a cleaned-up form of the original
     *        (footnote marks and parentheses removed); null if the same
     */
    void begin(String originalSentence, String text) {
        tally();
        original = originalSentence;
        sentences++;
        out.println();
        out.println("; " + "-".repeat(70));
        out.println("; sentence " + sentences + ": " + oneLine(originalSentence));
        if (text != null && !text.strip().equals(originalSentence.strip())) out.println("; read as: " + oneLine(text));
        out.flush();
    }

    //=======================================
    /**
     * Start a sentence given without {@link #begin}, as its own original, if none is started.
     *
     * @param sentence the sentence
     */
    private void ensureBegun(String sentence) {
        if (original == null) begin(sentence, sentence);
    }

    //=======================================
    /**
     * Record the large language model's rewrite of the sentence. Side effect: writes a comment.
     *
     * @param input the sentence given to the model
     * @param rewrite the model's rewrite
     */
    void simplified(String input, String rewrite) {
        ensureBegun(input);
        out.println("; simplified by the LLM to: " + oneLine(rewrite));
        simplified++;
    }

    //=======================================
    /**
     * Record one sentence of the model's rewrite, when it made several. Side effect: writes a
     * comment.
     *
     * @param sentence the sentence of the rewrite
     */
    void part(String sentence) {
        out.println(";   part: " + oneLine(sentence));
    }

    //=======================================
    /**
     * Record the translation chosen for a sentence. A translation that failed the sigma-rs
     * checks is written as a comment; one that passed is written as a formula, with any
     * warnings as comments. Side effect: writes to the file and updates the counts.
     *
     * @param sentence the sentence translated
     * @param best the reading chosen
     * @param validation the sigma-rs checks of the reading, or null if not checked
     * @param rejections the readings the ProcessTypes sheet rejected (only their number is written)
     * @param readings the number of readings found
     */
    void translated(String sentence, Parser.Result best, SigmaRs.Validation validation, List<String> rejections, int readings) {
        ensureBegun(sentence);
        List<String> invented = Simplifier.invented(best);
        if (!rejections.isEmpty())             // the reasons are in the log; a translation was found anyway
            out.println("; the ProcessTypes sheet rejected " + rejections.size() + " other interpretation"
                        + (rejections.size() == 1 ? "" : "s") + " (details in the log)");
        if (readings > 1) out.println("; " + readings + " readings; the best is given");
        if (!invented.isEmpty()) {
            withNewTerms++;
            out.println("; note: new terms not in SUMO or WordNet: " + String.join(", ", invented)
                        + " -- probably a word the grammar does not know; check the translation");
        }
        if (validation != null && validation.ran() && validation.errors() > 0) {
            partFailed = true;
            out.println("; failed sigma-rs's checks (" + validation.summary() + "), so it is left as a comment:");
            for (String msg : validation.messages()) out.println(";   " + oneLine(msg));
            out.println("; " + best.kif);
        } else {
            partOk = true;
            formulas++;
            if (validation != null && validation.ran() && validation.warnings() > 0) {
                out.println("; sigma-rs: " + validation.summary());
                for (String msg : validation.messages()) out.println(";   " + oneLine(msg));
            }
            out.println(best.kif);
        }
        out.flush();
    }

    //=======================================
    /**
     * Record a sentence with no translation, and why. Side effect: writes comments.
     *
     * @param sentence the sentence
     * @param why the reason there is no translation
     * @param rejections the ProcessTypes sheet's rejections, one comment each
     */
    void untranslated(String sentence, String why, List<String> rejections) {
        ensureBegun(sentence);
        partFailed = true;
        out.println("; no translation: " + oneLine(why));
        rejectionNotes(rejections);
        out.flush();
    }

    //=======================================
    /**
     * Record a question: its conjecture, as a comment, since a question is not asserted. Side
     * effect: writes comments.
     *
     * @param sentence the question
     * @param conjecture the formula to prove
     * @param readAs the question as it was read
     */
    void question(String sentence, String conjecture, String readAs) {
        ensureBegun(sentence);
        questions++;
        out.println("; a question, not a statement, so nothing is asserted; read as \"" + oneLine(readAs) + "\":");
        out.println("; " + conjecture);
        out.flush();
    }

    //=======================================
    /**
     * Record anything else worth knowing about the sentence. Side effect: writes a comment.
     *
     * @param sentence the sentence
     * @param text the note
     */
    void note(String sentence, String text) {
        ensureBegun(sentence);
        out.println("; " + oneLine(text));
        out.flush();
    }

    //=======================================
    /**
     * Write the ProcessTypes sheet's rejections as comments.
     *
     * @param rejections the rejections
     */
    private void rejectionNotes(List<String> rejections) {
        for (String rel : rejections) out.println("; ProcessTypes: " + oneLine(rel));
    }

    //=======================================
    /**
     * End a sentence when the next one starts without {@link #begin}: count it.
     */
    void end() { tally(); original = null; }

    //=======================================
    /**
     * Count the sentence just finished as translated (every part translated) or not, and
     * reset the record of its parts.
     */
    private void tally() {
        if (partOk && !partFailed) translated++;
        else if (partFailed) failed++;
        partOk = partFailed = false;
    }

    //=======================================
    /**
     * Count the last sentence and describe the whole file.
     *
     * @return the numbers of sentences, translations, failures, questions, formulas,
     *         simplifications and readings with new terms
     */
    String summary() {
        tally();
        return sentences + " sentence" + (sentences == 1 ? "" : "s") + ": " + translated + " translated, " + failed + " not"
               + (questions > 0 ? ", " + questions + " question" + (questions == 1 ? "" : "s") : "")
               + "; " + formulas + " formula" + (formulas == 1 ? "" : "s")
               + (simplified > 0 ? "; " + simplified + " simplified by the LLM" : "")
               + (withNewTerms > 0 ? "; " + withNewTerms + " with new terms" : "");
    }

    //=======================================
    /**
     * Write the summary at the end of the file and close it.
     */
    @Override public void close() {
        out.println();
        out.println("; " + "-".repeat(70));
        out.println("; " + summary());
        out.close();
    }

    //=======================================
    /**
     * Put text on one line, for a comment.
     *
     * @param text the text
     * @return the text with line breaks replaced by spaces, without surrounding whitespace
     */
    private static String oneLine(String text) { return text.replace("\r", " ").replace("\n", " ").strip(); }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("KifOut class: write a .kif file of translations with comments");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  d <file.kif> - write a short demonstration file (a sentence with no translation,");
        System.out.println("      a question and a note) and print its summary");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args -d and the file to write; anything else prints the help
     * @throws IOException if the file cannot be written
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || !args[0].equals("-d")) {
            showHelp();
            return;
        }
        try (KifOut kif = new KifOut(Path.of(args[1]), "the KifOut demonstration", "none")) {
            kif.begin("The glorp flies.", "The glorp flies.");
            kif.untranslated("The glorp flies.", "the word \"glorp\" is unknown", List.of());
            kif.begin("Who owns a car?", "Who owns a car?");
            kif.question("Who owns a car?", "(exists (?CAR) (and (instance ?CAR Automobile) (possesses ?WHO ?CAR)))",
                         "?WHO owns a car");
            kif.note("Who owns a car?", "a demonstration note");
            System.out.println(kif.summary());
        }
        System.out.println("written to " + args[1]);
    }
}
