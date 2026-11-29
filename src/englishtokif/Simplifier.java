package englishtokif;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Uses a large language model on this machine to rewrite arbitrary English into the
 * restricted English that the parser reads, and checks every rewrite with the parser: a
 * rewrite that the parser cannot read, or reads only by inventing new SUMO terms, goes
 * back to the model with the problems listed, up to a set number of attempts. The best
 * attempt wins; in AUTO mode the input itself is tried first and is kept if the model does
 * no better. A question must stay one question.
 *
 * Major methods: {@link #process} (one input sentence), {@link #loadPrompt} (the model's
 * instructions), and the static helpers {@link #invented}, {@link #sentences} and
 * {@link #clean}. Uses an {@link LlmClient} and a {@link Parser} (and {@link Questions}
 * for questions); used by {@link Main} and {@link Chat}. Each call of {@link #process}
 * keeps whether its input is a question in the object, so one object serves one sentence
 * at a time.
 */
public final class Simplifier {
    /**
     * When to ask the model: AUTO only for sentences the parser cannot read well, ALWAYS for
     * every sentence.
     */
    public enum Mode { AUTO, ALWAYS }

    /**
     * One rewrite: its text, what the parser made of each of its sentences, and the problems
     * found (none: the rewrite reads well).
     */
    public record Attempt(String text, List<Parsed> sentences, List<String> problems) {}

    /**
     * One sentence of a rewrite, with its readings and the rejections by the ProcessTypes sheet
     * met while parsing it.
     */
    public record Parsed(String sentence, List<Parser.Result> results, List<String> rejections) {}

    /**
     * What became of one input sentence: the input, the attempt chosen, whether it is a
     * rewrite, all the attempts, and the model's error, if any.
     */
    public record Outcome(String input, Attempt chosen, boolean simplified, List<Attempt> attempts, String error) {}

    private final LlmClient llm;
    private final Parser parser;
    private final String systemPrompt;
    private Mode mode = Mode.AUTO;
    private int maxAttempts = 3;

    //=======================================
    /**
     * Make a simplifier.
     *
     * @param llm the language model
     * @param parser the parser that checks the rewrites
     * @param systemPrompt the instructions for the model
     */
    public Simplifier(LlmClient llm, Parser parser, String systemPrompt) {
        this.llm = llm;
        this.parser = parser;
        this.systemPrompt = systemPrompt;
    }

    //=======================================
    /**
     * Set when the model is asked. Side effect: changes this simplifier.
     *
     * @param newMode AUTO or ALWAYS
     * @return this simplifier
     */
    public Simplifier mode(Mode newMode) { mode = newMode; return this; }

    /**
     * A check of a reading beyond the parser's: its problems, such as
     * sigma-rs's errors or terms it doesn't know (empty: it passes). A sentence
     * whose best reading fails it counts as not read, so the LLM is asked again.
     */
    private java.util.function.Function<Parser.Result, List<String>> validator;

    //=======================================
    /**
     * Add a check of a reading beyond the parser's, such as the sigma-rs errors or terms that
     * SUMO does not have. A sentence whose best reading fails it counts as not read, so the
     * model is asked again. Side effect: changes this simplifier.
     *
     * @param check gives the problems of a reading (empty: it passes)
     * @return this simplifier
     */
    public Simplifier validator(java.util.function.Function<Parser.Result, List<String>> check) {
        validator = check;
        return this;
    }

    //=======================================
    /**
     * Set how many times the model may be asked for one sentence. Side effect: changes this
     * simplifier.
     *
     * @param count the number of attempts (at least 1)
     * @return this simplifier
     */
    public Simplifier maxAttempts(int count) { maxAttempts = Math.max(1, count); return this; }

    //=======================================
    /**
     * The language model used.
     *
     * @return the client
     */
    public LlmClient llm() { return llm; }

    //=======================================
    /**
     * Read the instructions for the model: the given file, else data/simplify-prompt.txt
     * (in the current folder or beside the grammar), else the built-in copy.
     *
     * @param file the instructions file given by the user, or null
     * @param grammar the grammar file, whose folder is searched
     * @return the instructions
     * @throws IOException if a file is found but cannot be read
     */
    public static String loadPrompt(Path file, Path grammar) throws IOException {
        if (file != null) return Files.readString(file);
        Path parent = grammar.toAbsolutePath().getParent();
        for (Path path : new Path[]{Path.of("data", "simplify-prompt.txt"),
                                 parent == null ? null : parent.resolve("data/simplify-prompt.txt")})
            if (path != null && Files.isRegularFile(path)) return Files.readString(path);
        return DEFAULT_PROMPT;
    }

    //=======================================
    /**
     * Translate one input sentence, asking the model to simplify it first if needed. The
     * model is asked again, with the problems listed, until a rewrite reads well, the model
     * repeats itself, fails, or the attempts run out. Side effects: calls the language model
     * and logs the attempts; remembers whether the input is a question.
     *
     * @param input the input sentence
     * @return what became of it: the original is kept unless a rewrite does better
     */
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
        for (int round = 0; round < maxAttempts; round++) {
            String reply;
            if (Progress.verbosity() >= 3)
                for (LlmClient.Message message : chat.subList(Math.max(1, chat.size() - 1), chat.size()))   // the newest turn
                    Progress.log(3, "to the LLM (" + message.role() + "):\n" + message.content().indent(4).stripTrailing());
            try (Progress.Task task = Progress.start("asking the LLM to simplify (attempt " + (round + 1) + ")")) {
                reply = clean(llm.chat(chat));
            } catch (IOException | RuntimeException failure) {
                error = failure.getMessage();
                break;
            }
            if (reply.isEmpty()) { error = "the model gave an empty answer"; break; }
            boolean repeated = false;
            for (Attempt earlier : attempts) repeated |= earlier.text.equals(reply) && earlier != original;
            if (repeated) break;                                  // the model is stuck: stop asking
            Attempt attempt = check(reply);
            attempts.add(attempt);
            Progress.log(1, "LLM rewrite " + (round + 1) + ": " + reply.replace("\n", " / ")
                         + (attempt.problems.isEmpty() ? "  (reads well)" : "  (" + attempt.problems.size() + " problem(s))"));
            for (String problem : attempt.problems) Progress.log(2, "  " + problem);
            if (best == null || attempt.problems.size() < best.problems.size()
                    || (attempt.problems.size() == best.problems.size() && best == original && score(attempt) > score(original)))
                best = attempt;
            if (attempt.problems.isEmpty()) break;
            chat.add(new LlmClient.Message("assistant", reply));
            chat.add(new LlmClient.Message("user", "The translator could not handle that rewrite:\n- "
                + String.join("\n- ", attempt.problems)
                + "\nRewrite the original input again, following the rules, on one line.\nInput: " + input));
        }
        // the model failed, or did worse than the input (possible in ALWAYS mode): keep the input
        if (best == null || best.problems.size() > original.problems.size()) best = original;
        return new Outcome(input, best, best != original, attempts, error);
    }

    /** Whether the input being processed is a question. */
    private boolean question;

    //=======================================
    /**
     * Parse each sentence of a text and list what the parser could not do: no reading, new
     * terms invented, or the validator's problems. A question's rewrite must still be one
     * question, read as questions are.
     *
     * @param text the text (the input or a rewrite)
     * @return the attempt, with its readings and problems
     */
    private Attempt check(String text) {
        List<Parsed> parsed = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        if (question) {
            List<String> parts = sentences(text);
            String sentence = parts.size() == 1 ? parts.get(0) : text.replace("\n", " ");
            Questions.Rewrite rewrite = Questions.rewrite(sentence);
            if (parts.size() != 1 || !Questions.looksLikeQuestion(sentence) || rewrite.kind() == Questions.Kind.NOT_A_QUESTION)
                problems.add("\"" + sentence + "\" is not a question. The input is a question: keep it ONE question with the same "
                             + "question word (who, what, which, where, when, or is/does/can ... for yes/no), ending with \"?\".");
            else if (rewrite.kind() == Questions.Kind.UNSUPPORTED)
                problems.add("\"" + sentence + "\": " + rewrite.message());
            else {
                List<Questions.Reading> readings = Questions.readings(parser, rewrite, 1);
                List<Parser.Result> results = new ArrayList<>();
                for (Questions.Reading reading : readings) results.add(reading.result());
                parsed.add(new Parsed(sentence, results, List.of()));
                if (readings.isEmpty()) problems.add("\"" + sentence + "\": no reading. Use simpler words and only the consentenceuctions listed.");
            }
            return new Attempt(text, parsed, problems);
        }
        for (String sentence : sentences(text)) {
            List<Parser.Result> results = parser.parse(sentence);
            parsed.add(new Parsed(sentence, results, parser.rejections()));
            if (results.isEmpty()) {
                List<String> lacking = parser.droppedTerms();
                problems.add("\"" + sentence + "\": no reading. Use only the consentenceuctions listed."
                             + (lacking.isEmpty() ? "" : " The phrases read as " + String.join(", ", lacking)
                                + " are not terms SUMO has: use simpler, more common words for them, or leave them out."));
                continue;
            }
            List<String> invented = invented(results.get(0));
            if (!invented.isEmpty())
                problems.add("\"" + sentence + "\": " + (invented.size() == 1 ? "a word is" : "words are")
                             + " not in the vocabulary (read as new terms " + String.join(", ", invented)
                             + "). Use more common words, move adverbs to the end, or drop them.");
            else if (validator != null)
                for (String problem : validator.apply(results.get(0))) problems.add("\"" + sentence + "\": " + problem);
        }
        return new Attempt(text, parsed, problems);
    }

    //=======================================
    /**
     * The sum of the scores of the best readings of an attempt's sentences.
     *
     * @param attempt the attempt
     * @return the sum
     */
    private static double score(Attempt attempt) {
        double value = 0;
        for (Parsed parsed : attempt.sentences) if (!parsed.results.isEmpty()) value += parsed.results.get(0).score;
        return value;
    }

    //=======================================
    /**
     * The new terms a reading invents, other than the constants of proper names, which the
     * reading itself explains with (names "..." Constant).
     *
     * @param result the reading
     * @return the invented terms
     */
    static List<String> invented(Parser.Result result) {
        List<String> out = new ArrayList<>();
        for (String text : result.unknownTerms)
            if (!result.kif.contains("\" " + text + ")")) out.add(text);
        return out;
    }

    private static final Pattern SENTENCE_END = Pattern.compile(
        "(?<!\\b(?:Dr|Mr|Mrs|Ms|Mx|Prof|St|Jr|Sr|Mt|Inc|Ltd|Co|Corp|vs|etc))(?<=[.!?;])\\s+(?=[A-Z\"])");

    //=======================================
    /**
     * Split a rewrite into sentences, at line breaks and at sentence-ending punctuation
     * followed by a capital letter (not after abbreviations such as "Dr."). A final semicolon
     * becomes a period.
     *
     * @param text the rewrite
     * @return the sentences
     */
    static List<String> sentences(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R"))
            for (String sentence : SENTENCE_END.split(line.trim()))
                if (!sentence.isBlank()) out.add(sentence.trim().replaceAll(";$", "."));
        return out;
    }

    //=======================================
    /**
     * Clean a model's reply: drop labels ("Output:"), quotes, list markers and blank lines,
     * and stop at a line that starts the model's commentary ("Note:").
     *
     * @param reply the reply
     * @return the cleaned lines, joined by line breaks
     */
    static String clean(String reply) {
        List<String> lines = new ArrayList<>();
        for (String line : reply.split("\\R")) {
            String text = line.trim();
            if (text.isEmpty()) continue;
            text = text.replaceFirst("^(?i)(output|rewritten|rewrite|simplified|answer)\\s*:\\s*", "");
            text = text.replaceFirst("^([-*•]|\\d+[.)])\\s+", "");
            if (text.length() > 1 && (text.startsWith("\"") && text.endsWith("\"") || text.startsWith("“") && text.endsWith("”")))
                text = text.substring(1, text.length() - 1).trim();
            if (text.matches("(?i)^(input|note|explanation)\\s*:.*")) break;   // the model went on talking
            if (!text.isEmpty()) lines.add(text);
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

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("Simplifier class: rewrite English with a language model until the parser can read it");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  s <grammar> <llmSpec> \"<sentence>\" - simplify the sentence if the parser cannot read");
        System.out.println("      it well, and print the attempts and the readings (llmSpec: ollama:MODEL,");
        System.out.println("      openai:MODEL or command:CMD)");
        System.out.println("  a <grammar> <llmSpec> \"<sentence>\" - the same, always asking the model");
        System.out.println("  x \"<text>\" - print the sentences of a text, one per line");
        System.out.println("  c \"<reply>\" - print a model's reply without labels, quotes and commentary");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     * @throws IOException if the grammar or the instructions cannot be read
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-x" -> sentences(args[1]).forEach(System.out::println);
            case "-c" -> System.out.println(clean(args[1]));
            case "-s", "-a" -> {
                if (args.length < 4) { showHelp(); return; }
                Path grammarFile = Path.of(args[1]);
                Parser parser = new Parser(Main.loadGrammar(grammarFile));
                LlmClient llm = LlmClient.of(args[2], null, java.time.Duration.ofSeconds(120));
                Simplifier simplifier = new Simplifier(llm, parser, loadPrompt(null, grammarFile))
                    .mode(args[0].equals("-a") ? Mode.ALWAYS : Mode.AUTO);
                Outcome outcome = simplifier.process(args[3]);
                for (Attempt attempt : outcome.attempts())
                    System.out.println("attempt: " + attempt.text() + "\n  problems: " + attempt.problems());
                if (outcome.error() != null) System.out.println("error: " + outcome.error());
                System.out.println("chosen: " + outcome.chosen().text() + (outcome.simplified() ? " (simplified)" : ""));
                for (Parsed sentence : outcome.chosen().sentences())
                    System.out.println("  " + sentence.sentence() + "\n    "
                        + (sentence.results().isEmpty() ? "(no reading)" : sentence.results().get(0).kif));
            }
            default -> showHelp();
        }
    }
}
