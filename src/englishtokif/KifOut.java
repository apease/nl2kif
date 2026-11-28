package englishtokif;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

/**
 * A .kif file of translations (translate --kif-out FILE): each original
 * sentence as a comment, then its SUO-KIF, or comments saying why there is
 * none. A sentence the LLM simplified, a reading that invents new terms, one
 * that fails sigma-rs's checks, and the ProcessTypes rejections are noted too.
 * Only formulas that are safe to load are left uncommented: a reading with
 * sigma-rs errors, and a question's conjecture, are written as comments.
 */
final class KifOut implements AutoCloseable {
    private final Path file;
    private final PrintWriter out;
    private String original;                 // the sentence being translated, as in the source
    private int sentences, translated, failed, questions, withNewTerms, formulas, simplified;
    /** What happened to the current sentence's parts: one translated, one failed. */
    private boolean partOk, partFailed;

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

    Path file() { return file; }

    /**
     * A sentence of the source. text is what nl2kif is given, which may be a
     * cleaned-up form of the original (footnote marks and parentheses removed).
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

    /** A sentence given without begin(): its own original. */
    private void ensureBegun(String sentence) {
        if (original == null) begin(sentence, sentence);
    }

    /** The LLM's rewrite of the sentence. */
    void simplified(String input, String rewrite) {
        ensureBegun(input);
        out.println("; simplified by the LLM to: " + oneLine(rewrite));
        simplified++;
    }

    /** One sentence of the LLM's rewrite, when it made several. */
    void part(String sentence) {
        out.println(";   part: " + oneLine(sentence));
    }

    /** The translation chosen for a sentence. */
    void translated(String sentence, Parser.Result best, SigmaRs.Validation v, List<String> rejections, int readings) {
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
        if (v != null && v.ran() && v.errors() > 0) {
            partFailed = true;
            out.println("; failed sigma-rs's checks (" + v.summary() + "), so it is left as a comment:");
            for (String m : v.messages()) out.println(";   " + oneLine(m));
            out.println("; " + best.kif);
        } else {
            partOk = true;
            formulas++;
            if (v != null && v.ran() && v.warnings() > 0) {
                out.println("; sigma-rs: " + v.summary());
                for (String m : v.messages()) out.println(";   " + oneLine(m));
            }
            out.println(best.kif);
        }
        out.flush();
    }

    /** A sentence with no translation, and why. */
    void untranslated(String sentence, String why, List<String> rejections) {
        ensureBegun(sentence);
        partFailed = true;
        out.println("; no translation: " + oneLine(why));
        rejectionNotes(rejections);
        out.flush();
    }

    /** A question: its conjecture, as a comment (a question is not asserted). */
    void question(String sentence, String conjecture, String readAs) {
        ensureBegun(sentence);
        questions++;
        out.println("; a question, not a statement, so nothing is asserted; read as \"" + oneLine(readAs) + "\":");
        out.println("; " + conjecture);
        out.flush();
    }

    /** Anything else worth recording about the sentence. */
    void note(String sentence, String text) {
        ensureBegun(sentence);
        out.println("; " + oneLine(text));
        out.flush();
    }

    private void rejectionNotes(List<String> rejections) {
        for (String r : rejections) out.println("; ProcessTypes: " + oneLine(r));
    }

    /** Called when the next sentence starts without begin(). */
    void end() { tally(); original = null; }

    /** Count the sentence just finished: translated (every part), or not. */
    private void tally() {
        if (partOk && !partFailed) translated++;
        else if (partFailed) failed++;
        partOk = partFailed = false;
    }

    String summary() {
        tally();
        return sentences + " sentence" + (sentences == 1 ? "" : "s") + ": " + translated + " translated, " + failed + " not"
               + (questions > 0 ? ", " + questions + " question" + (questions == 1 ? "" : "s") : "")
               + "; " + formulas + " formula" + (formulas == 1 ? "" : "s")
               + (simplified > 0 ? "; " + simplified + " simplified by the LLM" : "")
               + (withNewTerms > 0 ? "; " + withNewTerms + " with new terms" : "");
    }

    @Override public void close() {
        out.println();
        out.println("; " + "-".repeat(70));
        out.println("; " + summary());
        out.close();
    }

    private static String oneLine(String s) { return s.replace("\r", " ").replace("\n", " ").strip(); }
}
