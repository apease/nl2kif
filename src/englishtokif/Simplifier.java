package englishtokif;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Uses a local large language model to rewrite arbitrary English into the
 * restricted English the parser handles, and checks every rewrite with the
 * parser: a rewrite the parser cannot read, or reads only by inventing new
 * SUMO terms, goes back to the model with the problems listed, up to a set
 * number of attempts. The best attempt wins; in AUTO mode the input itself is
 * tried first and is kept if the model does no better.
 */
public final class Simplifier {
    /** AUTO: only sentences the parser cannot read well go to the model. ALWAYS: every sentence does. */
    public enum Mode { AUTO, ALWAYS }

    /** One rewrite and what the parser made of it. */
    public record Attempt(String text, List<Parsed> sentences, List<String> problems) {}

    /** A sentence of a rewrite with its readings and the ProcessTypes rejections met while parsing it. */
    public record Parsed(String sentence, List<Parser.Result> results, List<String> rejections) {}

    /** What became of one input sentence. */
    public record Outcome(String input, Attempt chosen, boolean simplified, List<Attempt> attempts, String error) {}

    private final LlmClient llm;
    private final Parser parser;
    private final String systemPrompt;
    private Mode mode = Mode.AUTO;
    private int maxAttempts = 3;

    public Simplifier(LlmClient llm, Parser parser, String systemPrompt) {
        this.llm = llm;
        this.parser = parser;
        this.systemPrompt = systemPrompt;
    }

    public Simplifier mode(Mode m) { mode = m; return this; }

    /**
     * A check of a reading beyond the parser's: its problems, such as
     * sigma-rs's errors or terms it doesn't know (empty: it passes). A sentence
     * whose best reading fails it counts as not read, so the LLM is asked again.
     */
    private java.util.function.Function<Parser.Result, List<String>> validator;
    public Simplifier validator(java.util.function.Function<Parser.Result, List<String>> v) { validator = v; return this; }
    public Simplifier maxAttempts(int n) { maxAttempts = Math.max(1, n); return this; }
    public LlmClient llm() { return llm; }

    /** The instructions for the model: the given file, else data/simplify-prompt.txt, else the built-in copy. */
    public static String loadPrompt(Path file, Path grammar) throws IOException {
        if (file != null) return Files.readString(file);
        Path parent = grammar.toAbsolutePath().getParent();
        for (Path c : new Path[]{Path.of("data", "simplify-prompt.txt"),
                                 parent == null ? null : parent.resolve("data/simplify-prompt.txt")})
            if (c != null && Files.isRegularFile(c)) return Files.readString(c);
        return DEFAULT_PROMPT;
    }

    /** Translate one input sentence, simplifying it first if needed. */
    public Outcome process(String input) {
        List<Attempt> attempts = new ArrayList<>();
        question = Questions.looksLikeQuestion(input);
        Attempt original = check(input);
        if (mode == Mode.AUTO && original.problems.isEmpty())
            return new Outcome(input, original, false, List.of(original), null);
        if (mode == Mode.AUTO) attempts.add(original);

        List<LlmClient.Message> chat = new ArrayList<>();
        chat.add(new LlmClient.Message("system", systemPrompt));
        chat.add(new LlmClient.Message("user", (question
            ? "This input is a QUESTION: rewrite it as a simpler QUESTION with the same question word, ending with \"?\". "
              + "Never answer it and never turn it into a statement.\n" : "") + "Input: " + input));
        String error = null;
        Attempt best = mode == Mode.AUTO ? original : null;
        for (int n = 0; n < maxAttempts; n++) {
            String reply;
            if (Progress.verbosity() >= 3)
                for (LlmClient.Message m : chat.subList(Math.max(1, chat.size() - 1), chat.size()))   // the newest turn
                    Progress.log(3, "to the LLM (" + m.role() + "):\n" + m.content().indent(4).stripTrailing());
            try (Progress.Task t = Progress.start("asking the LLM to simplify (attempt " + (n + 1) + ")")) {
                reply = clean(llm.chat(chat));
            } catch (IOException | RuntimeException e) {
                error = e.getMessage();
                break;
            }
            if (reply.isEmpty()) { error = "the model gave an empty answer"; break; }
            boolean repeated = false;
            for (Attempt prev : attempts) repeated |= prev.text.equals(reply) && prev != original;
            if (repeated) break;                                  // the model is stuck: stop asking
            Attempt a = check(reply);
            attempts.add(a);
            Progress.log(1, "LLM rewrite " + (n + 1) + ": " + reply.replace("\n", " / ")
                         + (a.problems.isEmpty() ? "  (reads well)" : "  (" + a.problems.size() + " problem(s))"));
            for (String pr : a.problems) Progress.log(2, "  " + pr);
            if (best == null || a.problems.size() < best.problems.size()
                    || (a.problems.size() == best.problems.size() && best == original && score(a) > score(original)))
                best = a;
            if (a.problems.isEmpty()) break;
            chat.add(new LlmClient.Message("assistant", reply));
            chat.add(new LlmClient.Message("user", "The translator could not handle that rewrite:\n- "
                + String.join("\n- ", a.problems)
                + "\nRewrite the original input again, following the rules, on one line.\nInput: " + input));
        }
        // the model failed, or did worse than the input (possible in ALWAYS mode): keep the input
        if (best == null || best.problems.size() > original.problems.size()) best = original;
        return new Outcome(input, best, best != original, attempts, error);
    }

    /** Whether the input being processed is a question. */
    private boolean question;

    /**
     * Parse each sentence of a text and list what the parser could not do. A
     * question's rewrite must still be one question, read as questions are.
     */
    private Attempt check(String text) {
        List<Parsed> parsed = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        if (question) {
            List<String> ss = sentences(text);
            String s = ss.size() == 1 ? ss.get(0) : text.replace("\n", " ");
            Questions.Rewrite rw = Questions.rewrite(s);
            if (ss.size() != 1 || !Questions.looksLikeQuestion(s) || rw.kind() == Questions.Kind.NOT_A_QUESTION)
                problems.add("\"" + s + "\" is not a question. The input is a question: keep it ONE question with the same "
                             + "question word (who, what, which, where, when, or is/does/can ... for yes/no), ending with \"?\".");
            else if (rw.kind() == Questions.Kind.UNSUPPORTED)
                problems.add("\"" + s + "\": " + rw.message());
            else {
                List<Questions.Reading> rs = Questions.readings(parser, rw, 1);
                List<Parser.Result> results = new ArrayList<>();
                for (Questions.Reading r : rs) results.add(r.result());
                parsed.add(new Parsed(s, results, List.of()));
                if (rs.isEmpty()) problems.add("\"" + s + "\": no reading. Use simpler words and only the constructions listed.");
            }
            return new Attempt(text, parsed, problems);
        }
        for (String s : sentences(text)) {
            List<Parser.Result> rs = parser.parse(s);
            parsed.add(new Parsed(s, rs, parser.rejections()));
            if (rs.isEmpty()) {
                List<String> lacking = parser.droppedTerms();
                problems.add("\"" + s + "\": no reading. Use only the constructions listed."
                             + (lacking.isEmpty() ? "" : " The phrases read as " + String.join(", ", lacking)
                                + " are not terms SUMO has: use simpler, more common words for them, or leave them out."));
                continue;
            }
            List<String> invented = invented(rs.get(0));
            if (!invented.isEmpty())
                problems.add("\"" + s + "\": " + (invented.size() == 1 ? "a word is" : "words are")
                             + " not in the vocabulary (read as new terms " + String.join(", ", invented)
                             + "). Use more common words, move adverbs to the end, or drop them.");
            else if (validator != null)
                for (String pr : validator.apply(rs.get(0))) problems.add("\"" + s + "\": " + pr);
        }
        return new Attempt(text, parsed, problems);
    }

    private static double score(Attempt a) {
        double s = 0;
        for (Parsed p : a.sentences) if (!p.results.isEmpty()) s += p.results.get(0).score;
        return s;
    }

    /**
     * New terms a reading invents, other than the constants of proper names,
     * which the reading itself explains with (names "..." Constant).
     */
    static List<String> invented(Parser.Result r) {
        List<String> out = new ArrayList<>();
        for (String t : r.unknownTerms)
            if (!r.kif.contains("\" " + t + ")")) out.add(t);
        return out;
    }

    private static final Pattern SENTENCE_END = Pattern.compile(
        "(?<!\\b(?:Dr|Mr|Mrs|Ms|Mx|Prof|St|Jr|Sr|Mt|Inc|Ltd|Co|Corp|vs|etc))(?<=[.!?;])\\s+(?=[A-Z\"])");

    /** The sentences of a rewrite. */
    static List<String> sentences(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R"))
            for (String s : SENTENCE_END.split(line.trim()))
                if (!s.isBlank()) out.add(s.trim().replaceAll(";$", "."));
        return out;
    }

    /** The model's answer without labels, quotes, list markers or commentary lines. */
    static String clean(String reply) {
        List<String> lines = new ArrayList<>();
        for (String line : reply.split("\\R")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            l = l.replaceFirst("^(?i)(output|rewritten|rewrite|simplified|answer)\\s*:\\s*", "");
            l = l.replaceFirst("^([-*•]|\\d+[.)])\\s+", "");
            if (l.length() > 1 && (l.startsWith("\"") && l.endsWith("\"") || l.startsWith("“") && l.endsWith("”")))
                l = l.substring(1, l.length() - 1).trim();
            if (l.matches("(?i)^(input|note|explanation)\\s*:.*")) break;   // the model went on talking
            if (!l.isEmpty()) lines.add(l);
        }
        return String.join("\n", lines);
    }

    /** Used when data/simplify-prompt.txt cannot be found. */
    static final String DEFAULT_PROMPT = """
        You rewrite English sentences into a restricted English that a rule-based translator turns into formal logic. \
        Keep the meaning; never add facts. Write ONE line: the rewritten text only.
        Allowed: simple clauses (subject, verb, optional object, at most one prepositional phrase, adverb at the end); \
        "X is a Y", "X is ADJECTIVE", "X is on Y"; has, owns, wants; a/an/the/some/every/all/no/a few/my/your; \
        "not"/"doesn't"; "and", "or", "If S then S"; present, past, future (will), progressive; \
        questions stay questions with the same question word, ending with "?"; never answer them; \
        times at the end ("in 2024", "yesterday"); pronouns only I, me, my, you, your, here, there; proper names as given.
        Rewrite: he/she/it/they/who/which by repeating the noun phrase with "the"; relative clauses as separate clauses \
        joined by "and"; passive as active; adverbs to the end; because/although as "and"; idioms literally.
        Input: The tall man who lives next door gave his daughter a new bicycle yesterday.
        Output: A man gave a girl a new bicycle yesterday and the man is tall and the man is a parent of the girl.
        """;
}
