package englishtokif;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The command line of NL2KIF:
 * <pre>
 *   build OUT.grammar FILE|DIR...   compile .kif files (such as SUMO's) and WordNet into a grammar
 *   translate GRAMMAR [OPTIONS] [SENTENCE...]
 *                                   translate sentences (or standard input, one per line)
 *   selftest GRAMMAR                write English from every template and parse it back
 *   chat GRAMMAR                    assert statements to sigma-rs and ask it questions, in English
 *   status GRAMMAR [TESTFILE...]    translate the test problems and write an HTML status page
 *   alt-formats, sync-sigma, kb-check, dump   tools for the scripts and for checking
 * </pre>
 * Run with no arguments for every command's options.
 *
 * The translate command keeps its settings and state in static fields: the sigma-rs client
 * and its checks, the .kif output file, the transcript, and the statements translated so
 * far ("the session"), from which questions are answered. Major methods: {@link #main},
 * {@link #build}, {@link #translate}, {@link #emit} (one sentence's readings),
 * {@link #question}, {@link #selftest}, and the helpers {@link #loadGrammar},
 * {@link #render} and {@link #printedArgs} used by other classes. Uses nearly every other
 * class of the package.
 */
public class Main {

    static final Predicate<String> ENGLISH = lang -> lang.startsWith("English");

    //=======================================
    /**
     * Print the commands of this class, as its help screen.
     */
    public static void showHelp() {

        System.out.println("Main class: the command line of NL2KIF, a translator from English to SUO-KIF");
        System.out.println("  options and commands (verbosity options -v, -vv, -vvv may come first):");
        System.out.println("  -h - show this help screen");
        System.out.println("  --version - print the version");
        System.out.println("  build <out.grammar> <file|dir>... - compile .kif files (and WordNet) into a grammar");
        System.out.println("  translate <grammar> [options] [sentence...] - translate English to SUO-KIF");
        System.out.println("  selftest <grammar> - write English from every template and parse it back");
        System.out.println("  chat <grammar> [options] - converse with a sigma-rs knowledge base");
        System.out.println("  status <grammar> [testfile...] [options] - run the tests and write status.html");
        System.out.println("  alt-formats <grammar> <candidates.kif> <report.tsv> - check alternate format wordings");
        System.out.println("  sync-sigma <grammar> --sigma BIN --sigma-db DB - load sigma-rs with the grammar's files");
        System.out.println("  kb-check <grammar> [--development] - say whether the grammar is current with SUMO");
        System.out.println("  dump <grammar> - print the state transition graph");
        System.out.println("  (with no arguments, the full list of each command's options is printed)");
    }

    //=======================================
    /**
     * Run the command named by the first argument (after any verbosity options): see
     * {@link #showHelp}, and {@link #usage} for every command's options. Side effects: as the
     * command does; exits with status 1 on a missing or unknown command.
     *
     * @param args the command line
     * @throws IOException if a file cannot be read or written
     */
    public static void main(String[] args) throws IOException {
        args = Progress.parseArgs(args);
        if (args.length >= 1 && (args[0].equals("--version") || args[0].equals("version"))) {
            System.out.println("nl2kif " + VERSION);
            return;
        }
        if (args.length >= 1 && (args[0].equals("-h") || args[0].equals("--help"))) {
            showHelp();
            return;
        }
        if (args.length < 2) { usage(); System.exit(1); }
        switch (args[0]) {
            case "build" -> build(args);
            case "alt-formats" -> AltFormats.run(args);
            case "sync-sigma" -> SigmaSync.syncCommand(args);
            case "kb-check" -> SigmaSync.checkCommand(args);
            case "translate" -> translate(args);
            case "selftest" -> selftest(loadGrammar(Path.of(args[1])));
            case "status" -> TestStatus.statusCommand(args);
            case "chat" -> Chat.chatCommand(args);
            case "dump" -> System.out.print(loadGrammar(Path.of(args[1])).describe());
            default -> { usage(); System.exit(1); }
        }
    }

    //=======================================
    /**
     * Shorten a text for the progress display.
     *
     * @param text the text
     * @param count the longest length wanted
     * @return the text, or its start followed by "..."
     */
    static String abbreviate(String text, int count) {
        return text.length() <= count ? text : text.substring(0, count - 3) + "...";
    }

    //=======================================
    /**
     * Log the readings found and the ProcessTypes rejections: at verbosity 2 the first five
     * readings and three rejections, at verbosity 3 all of them. Side effect: writes to
     * standard error.
     *
     * @param results the readings, best first
     * @param rejections the ProcessTypes rejections
     */
    static void reportReadings(List<Parser.Result> results, List<String> rejections) {
        if (Progress.verbosity() < 2) return;
        Progress.log(2, results.size() + (results.size() == 1 ? " reading" : " readings"));
        int readings = Progress.verbosity() >= 3 ? results.size() : Math.min(5, results.size());
        for (int index = 0; index < readings; index++)
            Progress.log(2, String.format("  %d. [%.1f] %s", index + 1, results.get(index).score, results.get(index).kif));
        int shownRejections = Progress.verbosity() >= 3 ? rejections.size() : Math.min(3, rejections.size());
        for (int index = 0; index < shownRejections; index++) Progress.log(2, "  rejected: " + rejections.get(index));
        if (shownRejections < rejections.size())
            Progress.log(2, "  (" + (rejections.size() - shownRejections) + " more rejections in the log)");
    }

    //=======================================
    /**
     * Load a grammar file under the progress display, with the word preferences. Side effect:
     * reports progress.
     *
     * @param file the grammar file
     * @return the grammar
     * @throws IOException if the file cannot be read
     */
    static Grammar loadGrammar(Path file) throws IOException {
        try (Progress.Task task = Progress.start("loading grammar " + file.getFileName())) {
            Grammar grammar = Grammar.load(file);
            Progress.log(2, "grammar: " + grammar.taxonomy.size() + " typed terms");
            loadPreferences(grammar, file);
            return grammar;
        }
    }

    //=======================================
    /**
     * Apply data/word-preferences.csv (in the working folder or beside the grammar):
     * PHRASE,SYMBOL,PRIOR lines that set a word sense's prior, read every time the grammar is
     * loaded, so that no rebuild is needed. Side effect: changes the grammar's lexicon.
     *
     * @param grammar the grammar
     * @param grammarFile the grammar's file
     * @throws IOException if the file exists but cannot be read
     */
    static void loadPreferences(Grammar grammar, Path grammarFile) throws IOException {
        Path parent = grammarFile.toAbsolutePath().getParent();
        for (Path path : new Path[]{Path.of("data", "word-preferences.csv"),
                                 parent == null ? null : parent.resolve("data/word-preferences.csv")}) {
            if (path == null || !java.nio.file.Files.isRegularFile(path)) continue;
            int count = 0;
            for (String line : java.nio.file.Files.readAllLines(path)) {
                String text = line.strip();
                if (text.isEmpty() || text.startsWith("#")) continue;
                String[] fields = text.split("\\s*,\\s*");
                if (fields.length < 2) continue;
                grammar.preferTerm(fields[1], fields[0], fields.length > 2 ? Double.parseDouble(fields[2]) : 1.5);
                count++;
            }
            Progress.log(1, count + " word preferences from " + path);
            return;
        }
    }

    //=======================================
    /**
     * Print every command's options. Side effect: writes to standard error.
     */
    static void usage() {
        System.err.print(GENERAL_USAGE);
        System.err.print(TRANSLATE_USAGE);
    }

    private static final String GENERAL_USAGE = """
            usage: [-v | -vv | -vvv | --verbosity N] COMMAND ...
              --verbosity 0..3 (any command; -v, -vv, -vvv): 0 the usual messages, with a spinner
                               during long operations; 1 timings and choices; 2 commands run,
                               readings and rejections; 3 everything sent to and from sigma-rs and the LLM
              chat GRAMMAR [--name NAME] [--sigma PATH] [--sigma-db DIR] [--prover NAME]
                   [--prover-timeout S] [--tense ...] [--llm SPEC] [--no-frontier] [--frontier-model M]
                                               converse with a sigma-rs knowledge base: statements are
                                               asserted (and checked for contradictions in the
                                               background), questions are answered by a theorem prover
              status GRAMMAR [TESTFILE...] [-o status.html] [--selftest] [--timeout S]
                     [--process-types FILE|none] [--baseline OUT]
                                               translate every test problem (default tests/nl2kif-tests.txt;
                                               --selftest adds the template round trips) and write an HTML
                                               page: pass/fail, the reason for each failure, and timings
              build OUT.grammar FILE|DIR... [--wordnet DIR | --no-wordnet]
                                               compile format, termFormat and type statements from .kif
                                               files (a directory: all its top-level .kif files), and
                                               the WordNet-SUMO mappings (default: DIR/WordNetMappings)
            """;

    private static final String TRANSLATE_USAGE = """
              translate GRAMMAR [-t TERMFILE]... [-n N] [--strict] [SENTENCE...]
                                               translate English to SUO-KIF; reads stdin if no sentence
                                               -t  extra termFormat file(s) to add to the lexicon
                                               -n  show up to N readings (default 1)
                                               --strict  reject words that are not known terms
                                               --named-individuals  a first name is one constant (Kim), not ?KIM
                                               --kif-out FILE  also write the translations to a .kif file, each
                                                   sentence as a comment, with notes on failures; an input
                                                   line "ORIGINAL<TAB>TEXT" translates TEXT, citing ORIGINAL
                                               --source TEXT  where the sentences come from, for the file's header
                                               --vampire PATH  Vampire for questions (default: vampire on the PATH)
                                               --vampire-options "OPTS"  its options for questions
                                                   (default: --question_answering answer_literal)
                                               --no-vampire-qa  ask questions through sigma-rs's ask instead
                                               --tense ignore  no tense (the default); dates are still kept
                                               --tense now     tense relative to the constant Now
                                               --tense clock   tense relative to the current minute
                                               --now 2026-11-25T16:23  the time for --tense clock
                                                                (default: this computer's clock)
                                               --process-types FILE  ProcessTypes spreadsheet (CSV) that
                                                                restricts event clauses' case roles
                                                                (default: data/ProcessTypes.csv; "none": off)
                                               --log FILE       where to explain rejected interpretations
                                                                (default: translation.log)
                                               --frontier       simplify sentences with the Frontier model LLM
                                                                (the default, once authorized: start.sh asks, or
                                                                java englishtokif.Frontier -a), falling back to the
                                                                local LLM of --llm at 95% of its token budget
                                               --no-frontier    use only the local LLM of --llm
                                               --frontier-model M  the Frontier model LLM's model name (default: Frontier.DEFAULT_MODEL)
                                               --frontier-url URL  the provider's API (default: ANTHROPIC_BASE_URL,
                                                                else https://api.anthropic.com)
                                               --llm SPEC       simplify sentences with a local LLM:
                                                                ollama:MODEL, openai:MODEL (llama.cpp,
                                                                LM Studio, vLLM...) or command:CMD
                                               --llm-url URL    the LLM server (default: Ollama
                                                                localhost:11434, openai localhost:8080)
                                               --simplify auto|always  auto (default): only sentences
                                                                that don't parse well go to the LLM
                                               --llm-attempts N  rewrites to try per sentence (3)
                                               --llm-timeout S  seconds per LLM request (120)
                                               --llm-prompt FILE  instructions for the LLM (default:
                                                                data/simplify-prompt.txt)
                                               --validate       check readings with sigma-rs (syntax and
                                                                types) and choose the best of them
                                               --validate-candidates K  readings to check (5)
                                               --check-consistency  ask a sigma-rs prover whether the
                                                                chosen reading contradicts SUMO
                                               --prover native|vampire|eprover|embedded
                                               --prover-timeout S  prover time limit (30)
                                               --sigma PATH     the sigma-rs binary (default: sumo)
                                               --sigma-db DIR   sigma-rs's SUMO database (LMDB)
                                               --sigma-arg ARG  another argument for sigma-rs
                                                                (repeatable), e.g. -c or --config
                                               --transcript FILE  permanent transcript of translations and
                                                                the user's verdicts (default:
                                                                ~/.nl2kif/transcript.txt)
                                               --no-transcript  don't keep the transcript
                                               --no-ask         log without asking whether translations
                                                                are correct
              selftest GRAMMAR                 round-trip every template through English and back
              dump GRAMMAR                     print the state transition graph
            """;

    //=======================================
    /**
     * List the .kif files to read: each argument is a .kif file, or a folder whose top-level
     * .kif files are all read (except the tiny*.kif test versions of SUMO, which repeat
     * Merge.kif in cut-down form).
     *
     * @param args the arguments
     * @param from the first argument that names a file or folder
     * @return the files, in order
     * @throws IOException if a folder cannot be listed
     */
    static List<Path> kifFiles(String[] args, int from) throws IOException {
        List<Path> out = new ArrayList<>();
        for (int index = from; index < args.length; index++) {
            Path path = Path.of(args[index]);
            if (java.nio.file.Files.isDirectory(path)) {
                try (var listing = java.nio.file.Files.list(path)) {
                    listing.filter(file -> file.getFileName().toString().endsWith(".kif"))
                      .filter(file -> !file.getFileName().toString().startsWith("tiny"))
                      .sorted().forEach(out::add);
                }
            } else out.add(path);
        }
        return out;
    }

    //=======================================
    /**
     * The build command: read the .kif files, compile the template graph, add phrases made
     * from symbol names and the WordNet mappings, record the files, and save the grammar.
     * Options: --wordnet DIR (by default a WordNetMappings folder inside a folder argument),
     * --no-wordnet, --development. Side effects: writes the grammar file; prints a summary and
     * any warnings.
     *
     * @param args the command line: the command name, the output file, then files, folders and
     *        options
     * @throws IOException if a file cannot be read or written
     */
    static void build(String[] args) throws IOException {
        KifReader kifReader = new KifReader(ENGLISH);
        // --wordnet DIR: WordNet mapping directory; default: a WordNetMappings
        // directory inside any directory argument. --no-wordnet: skip WordNet.
        List<String> rest = new ArrayList<>();
        Path wordnet = null;
        boolean noWordnet = false, development = false;
        for (int index = 2; index < args.length; index++) {
            if (args[index].equals("--wordnet")) wordnet = Path.of(args[++index]);
            else if (args[index].equals("--no-wordnet")) noWordnet = true;
            else if (args[index].equals("--development")) development = true;
            else {
                rest.add(args[index]);
                Path mappings = Path.of(args[index]).resolve("WordNetMappings");
                if (wordnet == null && java.nio.file.Files.isDirectory(mappings)) wordnet = mappings;
            }
        }
        List<KbFiles.Entry> entries = kbEntries(rest, development);
        List<Path> files = new ArrayList<>();
        for (KbFiles.Entry entry : entries) files.add(entry.path());
        readKifFiles(kifReader, files);
        for (String warning : kifReader.warnings) System.err.println("warning: " + warning);
        Grammar grammar;
        try (Progress.Task task = Progress.start("compiling the template graph")) { grammar = Grammar.fromReader(kifReader); }
        noteLeftOut(kifReader);
        int generated = grammar.addDefaultPhrases();
        WordNet.Stats stats = null;
        if (wordnet != null && !noWordnet)
            try (Progress.Task task = Progress.start("loading WordNet mappings from " + wordnet)) { stats = WordNet.load(wordnet, grammar); }
        grammar.setKbFiles(entries, development);
        try (Progress.Task task = Progress.start("writing " + args[1])) { grammar.save(Path.of(args[1])); }
        printBuildSummary(args[1], files.size(), kifReader, grammar, generated, wordnet, stats);
    }

    //=======================================
    /**
     * Make the record of the knowledge base's files: a SUMO folder's files (with
     * --development, also its development/ folder), and any .kif files named, so that sigma-rs
     * can be kept in step with the grammar.
     *
     * @param paths the file and folder arguments
     * @param development whether to include SUMO's development/ files
     * @return the entries, with checksums
     * @throws IOException if a file or folder cannot be read
     */
    private static List<KbFiles.Entry> kbEntries(List<String> paths, boolean development) throws IOException {
        // the knowledge base's files: a SUMO directory's (with --development, also its development/
        // folder), and any .kif files named; recorded in the grammar so that sigma-rs can be kept in step
        List<KbFiles.Entry> entries = new ArrayList<>();
        for (String arg : paths) {
            Path path = Path.of(arg);
            if (java.nio.file.Files.isDirectory(path)) entries.addAll(KbFiles.sumo(path, development));
            else entries.add(KbFiles.entry("project", path));
        }
        return entries;
    }

    //=======================================
    /**
     * Read .kif files under the progress display. Side effect: fills the reader.
     *
     * @param kifReader the reader
     * @param files the files
     * @throws IOException if a file cannot be read
     */
    private static void readKifFiles(KifReader kifReader, List<Path> files) throws IOException {
        try (Progress.Task task = Progress.start("reading " + files.size() + " .kif files")) {
            int pos = 0;
            for (Path path : files) {
                task.update(path.getFileName() + " (" + (++pos) + "/" + files.size() + ")");
                Progress.log(2, "reading " + path);
                kifReader.read(path);
            }
        }
    }

    //=======================================
    /**
     * Say how many template forms were left out because they print no words besides their
     * arguments. Side effect: writes to standard error.
     *
     * @param kifReader the reader, with the templates
     */
    private static void noteLeftOut(KifReader kifReader) {
        List<String> leftOut = new ArrayList<>();
        for (Template template : kifReader.templates)
            for (boolean negated : new boolean[]{false, true})
                if (!Grammar.usable(template, negated) && (!negated || template.hasNegatedForm()) && !(negated && template.isFunction()))
                    leftOut.add(template.relation + (negated ? " (negated)" : "") + " \"" + template.source + "\"");
        if (!leftOut.isEmpty())
            System.err.println("note: " + leftOut.size() + " template forms print no words besides their"
                               + " arguments and were left out, e.g. " + leftOut.get(0));
    }

    //=======================================
    /**
     * Print what the build read and wrote. Side effect: writes to standard output.
     *
     * @param out the grammar file written
     * @param fileCount the number of .kif files read
     * @param kifReader the reader, with its counts
     * @param grammar the grammar
     * @param generated the number of phrases made from symbol names
     * @param wordnet the WordNet folder, or null
     * @param stats what WordNet added, or null if it was not loaded
     */
    private static void printBuildSummary(String out, int fileCount, KifReader kifReader, Grammar grammar, int generated,
                                          Path wordnet, WordNet.Stats stats) {
        System.out.printf("Read %d files: %d format, %d termFormat, %d instance, %d subclass, %d subAttribute,"
                          + " %d subrelation, %d domain/domainSubclass, %d range/rangeSubclass statements%n",
                          fileCount, kifReader.templates.size(), kifReader.terms.size(), kifReader.instances.size(), kifReader.subclasses.size(),
                          kifReader.subAttributes.size(), kifReader.subrelations.size(), kifReader.domains.size(), kifReader.ranges.size());
        System.out.printf("Wrote %s: %d templates, %d states, %d term phrases (%d generated from symbol names),"
                          + " %d typed terms%n",
                          out, grammar.templates().size(), grammar.states().size(), grammar.lexicon().size(), generated,
                          grammar.taxonomy.size());
        if (stats != null)
            System.out.printf("WordNet (%s): %d noun sense phrases, %d new named individuals, %d verbs, %d adjectives,"
                              + " %d adverbs, %d first names; %d noun complement mappings and %d senses without a"
                              + " mapping unused; %d stopwords get no noun/adjective/adverb senses%n",
                              wordnet, stats.nounPhrases(), stats.individuals(), stats.verbs(), stats.adjectives(), stats.adverbs(),
                              stats.firstNames(), stats.skippedComplementNouns(), stats.unmappedSenses(), stats.stopwords());
    }

    /**
     * The options of the translate command, other than those kept in this class's static
     * fields (--validate, --validate-candidates, --check-consistency, --prover-timeout).
     */
    private static final class TranslateOptions {
        int count = 1;
        boolean strict = false, named = false, noVampireQa = false, ask = true;
        Path kifOutFile = null, logFile = Path.of("translation.log"), llmPrompt = null, transcriptFile = Transcript.defaultFile();
        String kifSource = null, vampirePath = null, vampireOptions = null, processTypesArg = null;
        Parser.TenseMode tense = Parser.TenseMode.IGNORE;
        java.time.LocalDateTime clock = null;
        String llmSpec = null, llmUrl = null, sigmaExe = "sumo", prover = null;
        Simplifier.Mode simplify = Simplifier.Mode.AUTO;
        int llmAttempts = 3, llmTimeout = 120;
        final Frontier.Settings frontier = new Frontier.Settings();
        final List<String> sigmaArgs = new ArrayList<>(), sentences = new ArrayList<>();
    }

    //=======================================
    /**
     * The translate command: translate sentences given as arguments, or the lines of standard
     * input, printing and logging each translation, and with sigma-rs check them and answer
     * questions. Side effects: writes the log, and optionally a .kif file and the transcript;
     * may ask the user whether translations are right; may load SUMO into sigma-rs.
     *
     * @param args the command line, starting with the command name and the grammar file
     * @throws IOException if a file cannot be read or written
     */
    static void translate(String[] args) throws IOException {
        Path grammarFile = Path.of(args[1]);
        Grammar grammar = loadGrammar(grammarFile);
        TranslateOptions options = parseTranslateOptions(args, grammar);
        ProcessTypes sheet = loadProcessTypes(options.processTypesArg, grammarFile);
        shown = options.count;
        String backend = (validate || checkConsistency) ? setUpSigma(options, grammar, grammarFile) : null;
        Parser parser = new Parser(grammar).allowUnknownTerms(!options.strict)
            .maxResults(validate ? Math.max(options.count, candidates) : options.count).tenseMode(options.tense).clock(options.clock)
            .processTypes(sheet).namedIndividuals(options.named);
        if (sigma != null) VampireQa.configure(sigma, options.vampirePath, options.vampireOptions, options.noVampireQa, backend, parser);
        Simplifier simplifier = makeSimplifier(options, parser, grammarFile);
        if (options.transcriptFile != null) transcript = makeTranscript(options);
        try (java.io.PrintWriter log = new java.io.PrintWriter(java.nio.file.Files.newBufferedWriter(options.logFile))) {
            writeLogHeader(log, sheet, simplifier, options);
            if (options.kifOutFile != null) kifOut = openKifOut(options, grammar, simplifier);
            currentParser = parser;
            try {
                translateAll(parser, simplifier, options.sentences, log);
            } finally {
                if (kifOut != null) {
                    String summary = kifOut.summary();
                    kifOut.close();
                    System.err.println("SUO-KIF written to " + options.kifOutFile + " (" + summary + ")");
                    kifOut = null;
                }
            }
        }
        System.err.println("log written to " + options.logFile);
        if (transcript != null && transcript.summary() != null) System.err.println(transcript.summary());
    }

    //=======================================
    /**
     * Read the options of the translate command. Side effects: -t adds terms to the grammar;
     * --validate, --validate-candidates, --check-consistency and --prover-timeout set this
     * class's static fields; an unknown option exits with status 2.
     *
     * @param args the command line
     * @param grammar the grammar, to which -t files are added
     * @return the other options, and the sentences given
     */
    private static TranslateOptions parseTranslateOptions(String[] args, Grammar grammar) throws IOException {
        TranslateOptions options = new TranslateOptions();
        for (int index = 2; index < args.length; index++) {
            int llmWords = llmOption(options, args, index);      // --llm..., --simplify, --frontier...
            if (llmWords > 0) {
                index += llmWords - 1;
                continue;
            }
            switch (args[index]) {
                case "-t" -> {
                    KifReader kifReader = new KifReader(ENGLISH);
                    for (Path path : kifFiles(new String[]{args[++index]}, 0)) kifReader.read(path);
                    for (String warning : kifReader.warnings) System.err.println("warning: " + warning);
                    grammar.addAll(kifReader);
                    grammar.addDefaultPhrases();
                }
                case "-n" -> options.count = Integer.parseInt(args[++index]);
                case "--strict" -> options.strict = true;
                case "--named-individuals" -> options.named = true;
                case "--vampire" -> options.vampirePath = args[++index];
                case "--vampire-options" -> options.vampireOptions = args[++index];
                case "--no-vampire-qa" -> options.noVampireQa = true;
                case "--tense" -> options.tense = Parser.TenseMode.valueOf(args[++index].toUpperCase());
                case "--now" -> options.clock = java.time.LocalDateTime.parse(args[++index]);
                case "--process-types" -> options.processTypesArg = args[++index];
                case "--log" -> options.logFile = Path.of(args[++index]);
                case "--kif-out" -> options.kifOutFile = Path.of(args[++index]);
                case "--source" -> options.kifSource = args[++index];
                case "--validate" -> validate = true;
                case "--validate-candidates" -> candidates = Integer.parseInt(args[++index]);
                case "--check-consistency" -> checkConsistency = true;
                case "--prover" -> options.prover = args[++index];
                case "--prover-timeout" -> proverTimeout = Integer.parseInt(args[++index]);
                case "--sigma" -> options.sigmaExe = args[++index];
                case "--sigma-db" -> { options.sigmaArgs.add("--db"); options.sigmaArgs.add(args[++index]); }
                case "--sigma-arg" -> options.sigmaArgs.add(args[++index]);
                case "--transcript" -> options.transcriptFile = Path.of(args[++index]);
                case "--no-transcript" -> options.transcriptFile = null;
                case "--no-ask" -> options.ask = false;
                default -> {
                    if (args[index].startsWith("--") && args[index].length() > 2) {   // a mistyped or unknown option is not a sentence
                        System.err.println("translate: unknown option " + args[index] + " (see the usage: java englishtokif.Main)");
                        System.exit(2);
                    }
                    options.sentences.add(args[index]);
                }
            }
        }
        return options;
    }

    //=======================================
    /**
     * Set up sigma-rs for --validate and --check-consistency: make its database match the
     * grammar and make the client. Side effects: sets the static sigma-rs client; may load
     * SUMO into sigma-rs; exits on an unknown prover.
     *
     * @param options the translate options
     * @param grammar the grammar
     * @param grammarFile the grammar's file
     * @return the prover backend chosen, or null for sigma-rs's default
     * @throws IOException if sigma-rs's working folder cannot be made
     */
    private static String setUpSigma(TranslateOptions options, Grammar grammar, Path grammarFile) throws IOException {
        String backend = null;
        try {
            if (options.prover != null) backend = SigmaRs.backendName(options.prover);
        } catch (IllegalArgumentException error) {
            System.err.println("error: " + error.getMessage());
            System.exit(2);
        }
        // the constant Now of --tense now is declared in data/tense.kif, which SUMO lacks
        // the same .kif files as the grammar: SUMO's in the database, the project's with -f
        SigmaSync.ensureOrExit(options.sigmaExe, options.sigmaArgs, grammar);
        options.sigmaArgs.addAll(SigmaRs.projectFiles(grammar, grammarFile));
        sigma = new SigmaRs(options.sigmaExe, options.sigmaArgs, backend, proverTimeout);
        System.err.println("checking with sigma-rs: " + sigma.describe()
            + (validate ? "; validate up to " + candidates + " readings" : "")
            + (checkConsistency ? "; contradiction check with " + (options.prover == null ? "its default prover" : options.prover)
                                  + ", " + proverTimeout + " s" : ""));
        return backend;
    }

    //=======================================
    /**
     * Read one language model option of the translate command: --llm SPEC, --llm-url URL,
     * --llm-prompt FILE, --llm-attempts N, --llm-timeout S, --simplify MODE, or a frontier
     * option (--frontier, --no-frontier, --frontier-model MODEL, --frontier-url URL). Side
     * effect: changes the options.
     *
     * @param options the translate options
     * @param args the command line
     * @param index the position of the option
     * @return how many words the option took (0 if it is not a language model option)
     */
    private static int llmOption(TranslateOptions options, String[] args, int index) {
        int frontierWords = options.frontier.parse(args, index);
        if (frontierWords > 0) return frontierWords;
        String value = index + 1 < args.length ? args[index + 1] : null;
        switch (args[index]) {
            case "--llm" -> options.llmSpec = value;
            case "--llm-url" -> options.llmUrl = value;
            case "--llm-prompt" -> options.llmPrompt = Path.of(value);
            case "--llm-attempts" -> options.llmAttempts = Integer.parseInt(value);
            case "--llm-timeout" -> options.llmTimeout = Integer.parseInt(value);
            case "--simplify" -> options.simplify = Simplifier.Mode.valueOf(value.toUpperCase());
            default -> { return 0; }
        }
        return 2;
    }

    //=======================================
    /**
     * Make the language model simplifier: the Frontier model LLM, when it is authorized
     * (unless --no-frontier), with the local model of --llm as its fallback; or the local model
     * alone. With --validate, a rewrite that sigma-rs rejects counts as not read. Side effects:
     * prints which model is used; exits on a bad --llm specification.
     *
     * @param options the translate options
     * @param parser the parser
     * @param grammarFile the grammar's file, for finding the instructions
     * @return the simplifier, or null if there is no model to use
     * @throws IOException if the instructions cannot be read
     */
    private static Simplifier makeSimplifier(TranslateOptions options, Parser parser, Path grammarFile) throws IOException {
        LlmClient local = null;
        try {
            if (options.llmSpec != null)
                local = LlmClient.of(options.llmSpec, options.llmUrl, java.time.Duration.ofSeconds(options.llmTimeout));
        } catch (IllegalArgumentException error) {
            System.err.println("error: " + error.getMessage());
            System.exit(2);
        }
        LlmClient llm = Frontier.client(options.frontier, local, System.err);
        if (llm == null) return null;
        Simplifier simplifier = new Simplifier(llm, parser, Simplifier.loadPrompt(options.llmPrompt, grammarFile))
            .mode(options.simplify).maxAttempts(options.llmAttempts);
        System.err.println("simplifying with " + llm.describe() + " (" + options.simplify.name().toLowerCase() + ")");
        if (validate && sigma != null)       // a rewrite that sigma-rs rejects is not good enough: ask again
            simplifier.validator(result -> sigmaProblems(parser, sigma.validate(result.kif), result.kif));
        return simplifier;
    }

    //=======================================
    /**
     * Make the transcript, recording the options needed to replay the translations as tests.
     *
     * @param options the translate options
     * @return the transcript, asking at the terminal unless --no-ask or --kif-out is given
     */
    private static Transcript makeTranscript(TranslateOptions options) {
        // the options needed to replay these translations as tests
        List<String> testOptions = new ArrayList<>(List.of("--tense", options.tense.name().toLowerCase()));
        if (options.tense == Parser.TenseMode.CLOCK)
            testOptions.addAll(List.of("--now", (options.clock != null ? options.clock : java.time.LocalDateTime.now())
                                                .withSecond(0).withNano(0).toString()));
        if (options.strict) testOptions.add("--strict");
        if (options.named) testOptions.add("--named-individuals");
        if (options.processTypesArg != null)
            testOptions.addAll(List.of("--process-types", options.processTypesArg.equalsIgnoreCase("none") ? "none"
                                                 : Path.of(options.processTypesArg).toAbsolutePath().toString()));
        return new Transcript(options.transcriptFile, String.join(" ", testOptions),
                              options.ask && options.kifOutFile == null ? Transcript.forTerminal(STDIN) : null);
    }

    //=======================================
    /**
     * Write the log's header: the time, the ProcessTypes sheet, sigma-rs and the simplifier.
     * Side effect: writes to the log.
     *
     * @param log the log
     * @param sheet the ProcessTypes sheet, or null
     * @param simplifier the simplifier, or null
     * @param options the translate options
     */
    private static void writeLogHeader(java.io.PrintWriter log, ProcessTypes sheet, Simplifier simplifier, TranslateOptions options) {
        log.println("# English -> SUO-KIF translation log, " + java.time.LocalDateTime.now().withNano(0));
        log.println("# ProcessTypes: " + (sheet == null ? "none (case roles unrestricted)"
                    : sheet.file + " (" + sheet.rowCount() + " rows, " + sheet.processCount() + " processes)"));
        log.println("# sigma-rs: " + (sigma == null ? "none" : sigma.describe()
                    + (validate ? ", validate" : "") + (checkConsistency ? ", contradiction check" : "")));
        log.println("# Simplifier: " + (simplifier == null ? "none"
                    : simplifier.llm().describe() + ", " + options.simplify.name().toLowerCase() + ", up to "
                      + options.llmAttempts + " attempts"));
    }

    //=======================================
    /**
     * Open the .kif output file of --kif-out, with the settings in its header.
     *
     * @param options the translate options
     * @param grammar the grammar, for its record of files
     * @param simplifier the simplifier, or null
     * @return the file
     * @throws IOException if the file cannot be created
     */
    private static KifOut openKifOut(TranslateOptions options, Grammar grammar, Simplifier simplifier) throws IOException {
        List<String> settings = new ArrayList<>(List.of("--tense " + options.tense.name().toLowerCase()));
        settings.add("knowledge base: " + grammar.kbFiles().size() + " .kif files"
                     + (grammar.development() ? ", with SUMO's development/" : ", SUMO without development/"));
        if (options.named) settings.add("--named-individuals");
        if (validate) settings.add("--validate");
        if (simplifier != null) settings.add("--llm " + simplifier.llm().describe());
        return new KifOut(options.kifOutFile, options.kifSource, String.join("; ", settings));
    }

    /** This version of NL2KIF: printed by --version and in .kif files, to tell an old build from a new one. */
    static final String VERSION = "2026-12-06.1 (developer's manual: corrected test count, 204 of 220 pass with the toy provers)";

    /** The .kif file being written (--kif-out), or null. */
    static KifOut kifOut;
    /** The parser in use, for the words it did not know. */
    static Parser currentParser;

    /** Standard input, shared by the sentences and the answers to the transcript's questions. */
    static final BufferedReader STDIN = new BufferedReader(new InputStreamReader(System.in));
    /** Sentences are typed at an interactive prompt, so they need not be echoed. */
    static boolean typedAtPrompt;
    /** The permanent transcript (null: --no-transcript). */
    static Transcript transcript;
    /** The user's input when an LLM rewrote it into the sentence being emitted. */
    static String currentInput;

    //=======================================
    /**
     * Load the ProcessTypes sheet to use: the --process-types file; "none" for no restriction;
     * by default data/ProcessTypes.csv in the working folder or next to the grammar file, if
     * there is one. Side effects: reports what was loaded; exits with status 2 if a named
     * file is missing.
     *
     * @param arg the --process-types argument, or null
     * @param grammar the grammar file
     * @return the sheet, or null for none
     * @throws IOException if the sheet cannot be read
     */
    static ProcessTypes loadProcessTypes(String arg, Path grammar) throws IOException {
        if (arg != null && arg.equalsIgnoreCase("none")) return null;
        Path file = null;
        if (arg != null) {
            file = Path.of(arg);
            if (!java.nio.file.Files.isRegularFile(file)) {
                System.err.println("error: ProcessTypes spreadsheet not found: " + file);
                System.exit(2);
            }
        }
        else {
            Path parent = grammar.toAbsolutePath().getParent();
            for (Path path : new Path[]{Path.of("data", "ProcessTypes.csv"), parent == null ? null : parent.resolve("data/ProcessTypes.csv")})
                if (path != null && java.nio.file.Files.exists(path)) { file = path; break; }
        }
        if (file == null) return null;
        ProcessTypes sheet;
        try (Progress.Task task = Progress.start("loading ProcessTypes " + file.getFileName())) { sheet = ProcessTypes.load(file); }
        System.err.println("ProcessTypes: " + sheet.rowCount() + " rows for " + sheet.processCount() + " processes from " + file);
        return sheet;
    }

    //=======================================
    /**
     * Translate the sentences given, or else the lines of standard input (with a prompt when
     * it is a terminal and a transcript is kept). Side effects: as for {@link #translateLine}.
     *
     * @param parser the parser
     * @param simplifier the simplifier, or null
     * @param sentences the sentences given as arguments
     * @param log the log
     * @throws IOException if standard input cannot be read
     */
    static void translateAll(Parser parser, Simplifier simplifier, List<String> sentences, java.io.PrintWriter log)
            throws IOException {
        if (sentences.isEmpty()) {
            BufferedReader in = STDIN;
            boolean prompt = transcript != null && Transcript.stdinIsTerminal();
            typedAtPrompt = prompt;
            String line;
            while (true) {
                if (prompt) { System.out.print("> "); System.out.flush(); }
                if ((line = in.readLine()) == null) { if (prompt) System.out.println(); break; }
                if (!line.isBlank()) translateLine(parser, simplifier, line, log);
            }
        } else {
            for (String text : sentences) translateLine(parser, simplifier, text, log);
        }
    }

    //=======================================
    /**
     * Translate one input line. With --kif-out, a line "ORIGINAL&lt;TAB&gt;TEXT" gives the
     * sentence as it is in the source (written to the .kif file as a comment) and the text to
     * translate; otherwise the line is both. A failure is reported, not thrown. Side effects:
     * prints, logs, and writes to the .kif file.
     *
     * @param parser the parser
     * @param simplifier the simplifier, or null
     * @param line the line
     * @param log the log
     */
    static void translateLine(Parser parser, Simplifier simplifier, String line, java.io.PrintWriter log) {
        String text = line;
        if (kifOut != null) {
            int tab = line.indexOf('\t');
            String original = tab < 0 ? line : line.substring(0, tab);
            text = tab < 0 ? line : line.substring(tab + 1);
            kifOut.begin(original, text);
            if (text.isBlank()) { kifOut.untranslated(original, "nothing left to translate after clean-up", List.of()); kifOut.end(); return; }
        }
        try {
            translateOne(parser, simplifier, text, log);
        } catch (RuntimeException error) {
            System.err.println("error translating \"" + text + "\": " + error);
            if (kifOut != null) kifOut.untranslated(text, "the translator failed: " + error, List.of());
        }
        if (kifOut != null) kifOut.end();
    }

    //=======================================
    /**
     * Translate one sentence: a question is read as a question; otherwise, with a simplifier,
     * the sentence is simplified first if needed, and each sentence of the rewrite is emitted.
     * Side effects: prints, logs, may call the language model.
     *
     * @param parser the parser
     * @param simplifier the simplifier, or null
     * @param sentence the sentence
     * @param log the log
     */
    static void translateOne(Parser parser, Simplifier simplifier, String sentence, java.io.PrintWriter log) {
        if (Questions.looksLikeQuestion(sentence) && Questions.rewrite(sentence).kind() != Questions.Kind.NOT_A_QUESTION) {
            question(parser, simplifier, sentence, log);
            return;
        }
        if (simplifier == null) { show(parser, sentence, log); return; }
        Simplifier.Outcome outcome = simplifier.process(sentence);
        currentInput = sentence;
        System.out.println(sentence);
        log.println();
        log.println("== " + sentence);
        int count = 0;
        for (int index = 0; index < outcome.attempts().size(); index++) {
            Simplifier.Attempt attempt = outcome.attempts().get(index);
            boolean asGiven = index == 0 && attempt.text().equals(sentence);
            log.println("   " + (asGiven ? "as given" : "LLM rewrite " + (++count)) + ": " + attempt.text().replace("\n", " / ")
                        + (attempt == outcome.chosen() ? "   <- used" : ""));
            for (String problem : attempt.problems()) log.println("      problem: " + problem);
        }
        if (outcome.error() != null) {
            log.println("   LLM error: " + outcome.error());
            System.err.println("LLM error: " + outcome.error());
        }
        if (kifOut != null && outcome.simplified()) kifOut.simplified(sentence, outcome.chosen().text().replace("\n", " "));
        if (kifOut != null && outcome.error() != null) kifOut.note(sentence, "LLM error: " + outcome.error());
        if (outcome.simplified()) System.out.println("  simplified: " + outcome.chosen().text().replace("\n", " "));
        else if (outcome.attempts().stream().anyMatch(left -> left != outcome.chosen()) || outcome.error() != null) {
            System.out.println("  (kept as given: no rewrite read better)");
            log.println("   kept as given: no rewrite read better");
        }
        for (Simplifier.Parsed parsed : outcome.chosen().sentences()) {
            if (outcome.chosen().sentences().size() > 1) {
                if (kifOut != null) kifOut.part(parsed.sentence());
                System.out.println("  " + parsed.sentence());
                log.println("   -- " + parsed.sentence());
            }
            emit(parsed.sentence(), parsed.results(), parsed.rejections(), log);
        }
        currentInput = null;
        log.flush();
    }

    //=======================================
    /**
     * Translate a sentence without a simplifier and emit its readings. Side effects: prints
     * and logs.
     *
     * @param parser the parser
     * @param sentence the sentence
     * @param log the log
     */
    static void show(Parser parser, String sentence, java.io.PrintWriter log) {
        List<Parser.Result> results;
        try (Progress.Task task = Progress.start("translating \"" + abbreviate(sentence, 40) + "\"")) { results = parser.parse(sentence); }
        reportReadings(results, parser.rejections());
        if (!typedAtPrompt) System.out.println(sentence);      // typed at the "> " prompt: already on screen
        log.println();
        log.println("== " + sentence);
        emit(sentence, results, parser.rejections(), log);
        log.flush();
    }

    // ------------------------------------------------------------------ sigma-rs checks

    /** sigma-rs, when --validate or --check-consistency is on. */
    static SigmaRs sigma;
    static boolean validate, checkConsistency;
    /** The prover's time limit for questions and contradiction checks, in seconds. */
    static int proverTimeout = 30;
    /** Readings printed per sentence (-n), and readings validated to choose among. */
    static int shown = 1, candidates = 5;

    //=======================================
    /**
     * Print and log the readings of one sentence. With --validate the first readings are
     * checked by sigma-rs and reordered: fewest errors first, then fewest warnings, then the
     * parser's own ranking; readings that sigma-rs rejects are dropped. With
     * --check-consistency the chosen reading goes to a theorem prover. The translation is
     * recorded in the transcript and remembered for later questions. Side effects: prints,
     * logs, writes to the .kif file and the transcript, runs sigma-rs.
     *
     * @param sentence the sentence
     * @param results its readings, best first
     * @param rejections the ProcessTypes rejections
     * @param log the log
     */
    static void emit(String sentence, List<Parser.Result> results, List<String> rejections, java.io.PrintWriter log) {
        if (rejections.isEmpty()) log.println("   no interpretation rejected by ProcessTypes");
        for (String msg : rejections) log.println("   " + msg);
        if (results.isEmpty()) {
            emitNone(sentence, rejections, log);
            return;
        }
        Map<Parser.Result, SigmaRs.Validation> checked = new HashMap<>();
        List<Parser.Result> order = validateReadings(results, checked, log);
        if (validate && sigma != null && !checked.isEmpty()) {
            order = acceptedReadings(order, checked, sentence, rejections, log);
            if (order == null) return;
        }
        List<Parser.Result> displayed = order.subList(0, Math.min(shown, order.size()));
        for (int index = 0; index < displayed.size(); index++) {
            Parser.Result result = displayed.get(index);
            SigmaRs.Validation validation = checked.get(result);
            System.out.println("  " + (displayed.size() > 1 ? (index + 1) + " " : "") + "=> " + result
                               + (validation == null ? "" : "   {sigma-rs: " + validation.summary() + "}"));
        }
        Parser.Result best = order.get(0);
        log.println("   result: " + best.kif);
        if (kifOut != null) kifOut.translated(sentence, best, checked.get(best), rejections, results.size());
        if (checkConsistency && sigma != null) reportConsistency(best, sentence, log);
        Transcript.Judgement judgement = transcript == null ? Transcript.Judgement.NOT_ASKED
                                 : transcript.record(sentence, currentInput, new ArrayList<>(displayed));
        if (!judgement.asked()) remember(sentence, best.kif);                       // not judged: the translation stands
        else if (judgement.correction() != null) remember(sentence, judgement.correction());
        else if (!judgement.correct().isEmpty()) remember(sentence, displayed.get(judgement.correct().get(0) - 1).kif);
        else log.println("   not remembered for questions: the user said the translation is wrong");
    }

    //=======================================
    /**
     * Report a sentence with no reading. Side effects: prints, logs, writes to the .kif file
     * and the transcript (and remembers a correction the user types).
     *
     * @param sentence the sentence
     * @param rejections the ProcessTypes rejections
     * @param log the log
     */
    private static void emitNone(String sentence, List<String> rejections, java.io.PrintWriter log) {
        System.out.println("  => no matching template");
        log.println("   result: no reading");
        if (kifOut != null) {
            List<String> unknown = currentParser == null ? List.of() : currentParser.unknownWords();
            List<String> lacking = currentParser == null ? List.of() : currentParser.droppedTerms();
            kifOut.untranslated(sentence, (unknown.isEmpty()
                ? "every word is in the lexicon, but no template, copula, event clause or connective pattern covers the sentence"
                : "not in the lexicon: " + String.join(", ", unknown))
                + (lacking.isEmpty() ? "" : "; readings that made terms SUMO lacks (" + String.join(", ", lacking) + ") were rejected"),
                rejections);
        }
        if (transcript != null) {
            Transcript.Judgement judgement = transcript.record(sentence, currentInput, List.of());
            if (judgement.correction() != null) remember(sentence, judgement.correction());
        }
    }

    //=======================================
    /**
     * Check the first readings with sigma-rs (when --validate is on) and reorder them: fewest
     * errors, then fewest warnings, the parser's order breaking ties. Side effects: runs
     * sigma-rs, fills the map of checks, logs.
     *
     * @param results the readings, best first
     * @param checked filled with each checked reading's validation
     * @param log the log
     * @return the readings, reordered
     */
    private static List<Parser.Result> validateReadings(List<Parser.Result> results, Map<Parser.Result, SigmaRs.Validation> checked,
                                                        java.io.PrintWriter log) {
        List<Parser.Result> order = new ArrayList<>(results);
        if (!validate || sigma == null) return order;
        int limit = Math.min(Math.max(candidates, 1), results.size());
        for (int index = 0; index < limit; index++) {
            SigmaRs.Validation validation = sigma.validate(results.get(index).kif);
            checked.put(results.get(index), validation);
            log.println("   sigma-rs validate, reading " + (index + 1) + ": "
                        + (validation.ran() ? validation.summary() : "not validated: " + validation.failure()) + "   " + results.get(index).kif);
            for (String message : validation.messages()) log.println("      " + message);
            if (!validation.ran()) {
                System.err.println("sigma-rs: " + validation.failure());
                break;                                        // the tool is not working: don't try the rest
            }
        }
        List<Parser.Result> ranked = new ArrayList<>(order.subList(0, Math.min(limit, order.size())));
        ranked.sort(Comparator.comparingInt((Parser.Result result) -> badness(checked.get(result), 0))
                              .thenComparingInt(result -> badness(checked.get(result), 1)));   // stable: parser order breaks ties
        for (int index = 0; index < ranked.size(); index++) order.set(index, ranked.get(index));
        if (order.get(0) != results.get(0)) {
            int was = results.indexOf(order.get(0)) + 1;
            log.println("   sigma-rs chose reading " + was + " over the parser's first choice");
        }
        return order;
    }

    //=======================================
    /**
     * Keep the readings that sigma-rs accepts (no errors, no unknown terms); if sigma-rs is not
     * working, keep them all. Side effects: when none is accepted, prints and logs why and
     * writes to the .kif file and the transcript.
     *
     * @param order the readings, in order
     * @param checked each checked reading's validation
     * @param sentence the sentence
     * @param rejections the ProcessTypes rejections
     * @param log the log
     * @return the readings accepted, or null if none is
     */
    private static List<Parser.Result> acceptedReadings(List<Parser.Result> order, Map<Parser.Result, SigmaRs.Validation> checked,
                                                        String sentence, List<String> rejections, java.io.PrintWriter log) {
        // a reading sigma-rs rejects (errors, or terms it does not know) is not a translation
        List<Parser.Result> passing = new ArrayList<>();
        List<String> why = new ArrayList<>();
        for (Parser.Result result : order) {
            SigmaRs.Validation validation = checked.get(result);
            List<String> problems = validation == null ? List.of() : sigmaProblems(currentParser, validation, result.kif);
            if (validation != null && !validation.ran()) { passing = new ArrayList<>(order); why.clear(); break; }   // sigma-rs not working
            if (problems.isEmpty() && validation != null) passing.add(result);
            else if (validation != null && why.isEmpty()) why.addAll(problems);
        }
        if (!passing.isEmpty()) return passing;
        System.out.println("  => rejected by sigma-rs: " + String.join("; ", why));
        log.println("   result: no reading sigma-rs accepts: " + String.join("; ", why));
        if (kifOut != null) kifOut.untranslated(sentence, "every reading was rejected by sigma-rs: " + String.join("; ", why), rejections);
        if (transcript != null) transcript.record(sentence, currentInput, List.of());
        return null;
    }

    //=======================================
    /**
     * Ask a theorem prover whether the chosen reading contradicts SUMO, and report what it
     * found. Side effects: runs the prover, prints and logs.
     *
     * @param best the chosen reading
     * @param sentence the sentence
     * @param log the log
     */
    private static void reportConsistency(Parser.Result best, String sentence, java.io.PrintWriter log) {
        SigmaRs.Consistency consistency = sigma.checkConsistency(best.kif, sentence);
        switch (consistency.verdict()) {
            case CONTRADICTION -> {
                System.out.println("  !! contradicts SUMO: " + consistency.detail());
                log.println("   consistency: CONTRADICTION with SUMO");
                int count = 0;
                for (List<SigmaRs.Axiom> axioms : consistency.contradictions()) {
                    log.println("      contradiction " + (++count) + ", from:");
                    for (SigmaRs.Axiom axiom : axioms) {
                        log.println("         " + axiom);
                        System.out.println("       " + axiom);
                    }
                }
            }
            case NO_CONTRADICTION_FOUND -> {
                System.out.println("  consistency: " + consistency.detail());
                log.println("   consistency: " + consistency.detail());
            }
            case ERROR -> {
                System.err.println("sigma-rs: " + consistency.detail());
                log.println("   consistency: not checked: " + consistency.detail());
            }
        }
    }

    // ------------------------------------------------------------------ questions, answered from this session's statements

    /** The statements translated in this run, {English, SUO-KIF}: what questions are answered from (with SUMO). */
    static final List<String[]> session = new ArrayList<>();
    private static Path sessionFile;

    //=======================================
    /**
     * Remember a statement's translation for later questions (a question's own form is not
     * remembered). Side effect: adds to the session.
     *
     * @param english the sentence
     * @param kif its translation
     */
    static void remember(String english, String kif) {
        if (kif.matches("(?s).*\\?(WHO|WHAT|WHERE|WHEN)\\b.*")) return;     // a question's form, not a statement
        session.add(new String[]{english, kif});
    }

    //=======================================
    /**
     * Write the session's statements to a temporary .kif file for the prover. Side effect:
     * creates (once) and rewrites the file.
     *
     * @return the file, or null if there are no statements yet
     * @throws IOException if the file cannot be written
     */
    private static Path sessionKif() throws IOException {
        if (session.isEmpty()) return null;
        if (sessionFile == null) {
            sessionFile = java.nio.file.Files.createTempFile("nl2kif-session-", ".kif");
            sessionFile.toFile().deleteOnExit();
        }
        Answerer.writeFacts(sessionFile, session);
        return sessionFile;
    }

    //=======================================
    /**
     * Translate a question: read it as questions are in chat mode (never simplified into a
     * statement), show its conjecture, and with sigma-rs answer it from SUMO and the
     * statements translated earlier in this session. Side effects: prints, logs, writes to the
     * .kif file and the transcript, runs sigma-rs and the prover.
     *
     * @param parser the parser
     * @param simplifier the simplifier, or null
     * @param sentence the question
     * @param log the log
     */
    static void question(Parser parser, Simplifier simplifier, String sentence, java.io.PrintWriter log) {
        if (!typedAtPrompt) System.out.println(sentence);
        log.println();
        log.println("== " + sentence + "   (question)");
        Questions.Rewrite rewrite = Questions.rewrite(sentence);
        if (rewrite.kind() == Questions.Kind.UNSUPPORTED) {
            if (kifOut != null) kifOut.untranslated(sentence, "a question that is not supported: " + rewrite.message(), List.of());
            System.out.println("  " + rewrite.message());
            log.println("   not supported: " + rewrite.message());
            log.flush();
            return;
        }
        ReadQuestion read = readQuestion(parser, simplifier, sentence, rewrite, log);
        if (read.readings.isEmpty()) {
            List<String> unknown = parser.unknownWords();
            System.out.println("  => no reading of the question" + (unknown.isEmpty() ? "" : " (not in the lexicon: " + String.join(", ", unknown) + ")"));
            if (kifOut != null) kifOut.untranslated(sentence, "a question with no reading" + (unknown.isEmpty() ? "" : "; not in the lexicon: " + String.join(", ", unknown)), List.of());
            log.println("   result: no reading");
            if (transcript != null) transcript.record(read.asked, read.asked.equals(sentence) ? null : sentence, List.of());
            log.flush();
            return;
        }
        // the conjectures, validated, best first
        List<Parser.Result> conj = new ArrayList<>();
        List<String> bodies = new ArrayList<>(), forms = new ArrayList<>();
        for (Questions.Reading reading : read.readings)
            addConjecture(parser, read.rewrite, reading, conj, bodies, forms, log);
        if (conj.isEmpty()) {
            System.out.println("  => every reading of the question fails sigma-rs's checks (see " + "the log)");
            log.flush();
            return;
        }
        if (kifOut != null) { kifOut.question(sentence, conj.get(0).kif, forms.get(0)); log.flush(); return; }
        if (sigma != null) answer(parser, read.rewrite, conj, bodies, forms, log);
        else System.out.println("  (not answered: questions are answered from SUMO and this session's statements by sigma-rs;"
                                + " give --validate --sigma PATH, as ./start.sh does)");
        if (transcript != null)
            transcript.record(read.asked, read.asked.equals(sentence) ? null : sentence,
                              new ArrayList<>(conj.subList(0, Math.min(Math.max(shown, 1), conj.size()))));
        log.flush();
    }

    /**
     * A question as read: its statement forms, its readings, and the question asked (perhaps
     * simplified).
     */
    private record ReadQuestion(Questions.Rewrite rewrite, List<Questions.Reading> readings, String asked) {}

    //=======================================
    /**
     * Read a question: its readings, or if it has none and a simplifier is set, those of the
     * simplified question (if it is still the same kind of question). Side effects: may call
     * the language model; logs the attempts.
     *
     * @param parser the parser
     * @param simplifier the simplifier, or null
     * @param sentence the question
     * @param rewrite its statement forms
     * @param log the log
     * @return the question as read
     */
    private static ReadQuestion readQuestion(Parser parser, Simplifier simplifier, String sentence, Questions.Rewrite rewrite,
                                             java.io.PrintWriter log) {
        List<Questions.Reading> readings = Questions.readings(parser, rewrite, 3);
        if (!readings.isEmpty() || simplifier == null) return new ReadQuestion(rewrite, readings, sentence);
        Simplifier.Outcome outcome = simplifier.process(sentence);
        for (Simplifier.Attempt attempt : outcome.attempts())
            log.println("   " + (attempt.text().equals(sentence) ? "as given" : "LLM rewrite") + ": " + attempt.text().replace("\n", " / ")
                        + (attempt == outcome.chosen() ? "   <- used" : "") + (attempt.problems().isEmpty() ? "" : "   (" + String.join("; ", attempt.problems()) + ")"));
        if (outcome.error() != null) { log.println("   LLM error: " + outcome.error()); System.err.println("LLM error: " + outcome.error()); }
        if (outcome.simplified()) {
            Questions.Rewrite simpler = Questions.rewrite(outcome.chosen().text());
            List<Questions.Reading> simplerReadings = simpler.kind() == rewrite.kind() ? Questions.readings(parser, simpler, 3) : List.of();
            if (!simplerReadings.isEmpty()) {
                System.out.println("  simplified: " + outcome.chosen().text());
                return new ReadQuestion(simpler, simplerReadings, outcome.chosen().text());
            }
        }
        return new ReadQuestion(rewrite, readings, sentence);
    }

    //=======================================
    /**
     * Add a reading's conjecture to the list, unless sigma-rs (with --validate) finds errors in
     * it; print the first few. Side effects: adds to the lists, runs sigma-rs, prints, logs.
     *
     * @param parser the parser
     * @param rewrite the question
     * @param reading the reading
     * @param conj the conjectures so far
     * @param bodies the readings' formulas so far
     * @param forms the readings' statement forms so far
     * @param log the log
     */
    private static void addConjecture(Parser parser, Questions.Rewrite rewrite, Questions.Reading reading, List<Parser.Result> conj,
                                      List<String> bodies, List<String> forms, java.io.PrintWriter log) {
        String conjecture = Questions.conjecture(parser, rewrite, reading.result().kif);
        String note = "";
        if (validate && sigma != null) {
            SigmaRs.Validation validation = sigma.validate(conjecture);
            log.println("   sigma-rs validate: " + (validation.ran() ? validation.summary() : "not validated: " + validation.failure()) + "   " + conjecture);
            if (validation.ran() && validation.errors() > 0) return;            // a reading sigma-rs rejects is not asked
            if (validation.ran()) note = "   {sigma-rs: " + validation.summary() + "}";
        }
        conj.add(new Parser.Result(conjecture, reading.result().score, reading.result().unknownTerms));
        bodies.add(reading.result().kif);
        forms.add(reading.sentence());
        log.println("   reading: \"" + reading.sentence() + "\" => " + conjecture);
        if (conj.size() <= Math.max(shown, 1))
            System.out.println("  " + (shown > 1 ? conj.size() + " " : "") + "=> " + conjecture
                               + "   [read as \"" + reading.sentence() + "\"]" + note);
    }

    //=======================================
    /**
     * Ask the prover a question, from SUMO and this session's statements, and print the
     * answer. Side effects: writes the session file, runs the prover, prints, logs the proof.
     *
     * @param parser the parser
     * @param rewrite the question
     * @param conj the conjectures, best first
     * @param bodies the readings' formulas
     * @param forms the readings' statement forms
     * @param log the log
     */
    private static void answer(Parser parser, Questions.Rewrite rewrite, List<Parser.Result> conj, List<String> bodies, List<String> forms,
                               java.io.PrintWriter log) {
        Path kb;
        try { kb = sessionKif(); } catch (IOException error) { System.out.println("  (not answered: " + error.getMessage() + ")"); return; }
        List<Answerer.Ask> asks = new ArrayList<>();
        for (int index = 0; index < conj.size(); index++)
            asks.add(new Answerer.Ask(forms.get(index), bodies.get(index), conj.get(index).kif,
                                      rewrite.kind() == Questions.Kind.WHEN ? Questions.whenDuringConjecture(parser, bodies.get(index)) : null));
        String from = "SUMO" + (session.isEmpty() ? "" : " and the " + session.size() + " statement"
                                + (session.size() == 1 ? "" : "s") + " translated in this session");
        Answerer.Answer reply = Answerer.answer(sigma, rewrite, asks, session, kb, proverTimeout, log);
        switch (reply.kind()) {
            case YES, NO, VALUE -> System.out.println("  answer: " + reply.text() + "   (proved from " + from + "; proof in the log)");
            case TIMEOUT -> System.out.println("  answer: unknown -- " + reply.detail() + " (--prover-timeout S gives it longer)");
            case UNKNOWN -> System.out.println("  answer: unknown -- the prover found no proof from " + from);
            case ERROR -> System.out.println("  (not answered: " + reply.detail() + ")");
        }
    }

    //=======================================
    /**
     * Say why sigma-rs rejects a reading: its errors, and the symbols it does not know other
     * than names the reading explains and the grammar's own lexicon terms.
     *
     * @param parser the parser, for the lexicon (may be null)
     * @param validation sigma-rs's checks of the reading (null: not checked)
     * @param kif the reading
     * @return the problems; empty if accepted or not checked
     */
    static List<String> sigmaProblems(Parser parser, SigmaRs.Validation validation, String kif) {
        List<String> out = new ArrayList<>();
        if (validation == null || !validation.ran()) return out;
        if (validation.errors() > 0) {
            List<String> errors = new ArrayList<>();
            for (String msg : validation.messages()) if (msg.toLowerCase().contains("error")) errors.add(msg.strip().split("\\R")[0]);
            out.add("sigma-rs found " + validation.errors() + (validation.errors() == 1 ? " error" : " errors")
                    + (errors.isEmpty() ? "" : ": " + String.join("; ", errors.subList(0, Math.min(2, errors.size())))));
        }
        List<String> unknown = new ArrayList<>();
        for (String sym : validation.unknownSymbols())
            if (!kif.contains("\" " + sym + ")") && (parser == null || !parser.isLexiconTerm(sym))) unknown.add(sym);
        if (!unknown.isEmpty())
            out.add("sigma-rs's knowledge base has no term " + String.join(", ", unknown)
                    + ". Say that part with other, more common words, or leave it out.");
        return out;
    }

    //=======================================
    /**
     * The sort key of a reading's validation: its errors or its warnings; a reading not
     * validated sorts after the validated ones.
     *
     * @param validation the validation, or null
     * @param field 0 for errors, 1 for warnings
     * @return the key
     */
    private static int badness(SigmaRs.Validation validation, int field) {
        if (validation == null || !validation.ran()) return field == 0 ? 1_000_000 : 0;
        return field == 0 ? validation.errors() : validation.warnings();
    }

    //=======================================
    /**
     * Write a template's English with given phrases for its arguments, as SigmaKEE does.
     *
     * @param template the template
     * @param negated whether to write the negated form
     * @param argPhrases the phrase of each argument, in order
     * @return the English
     */
    static String render(Template template, boolean negated, List<String> argPhrases) {
        StringBuilder sb = new StringBuilder();
        for (Template.Element element : template.expand(negated)) {
            if (sb.length() > 0) sb.append(' ');
            if (element.isList()) {
                sb.append(argPhrases.get(element.arg - 1)).append(' ').append(element.delim.equals(" ") ? "" : element.delim + " ")
                  .append(argPhrases.get(element.arg));
            } else if (element.isArg()) {
                sb.append(argPhrases.get(element.arg - 1)).append(element.optionalSuffix ? "" : element.suffix);
            } else sb.append(element.word);
        }
        return sb.toString();
    }

    //=======================================
    /**
     * The argument numbers a template prints, with two for a list.
     *
     * @param template the template
     * @return the argument numbers, in order
     */
    static java.util.SortedSet<Integer> printedArgs(Template template) {
        java.util.SortedSet<Integer> printed = new java.util.TreeSet<>();
        for (Template.Element element : template.expand(false)) {
            if (element.isList()) { printed.add(element.arg); printed.add(element.arg + 1); }
            else if (element.isArg()) printed.add(element.arg);
        }
        return printed;
    }

    //=======================================
    /**
     * The selftest command: for every relation template, fill the arguments with phrases of
     * known terms, write the positive and negated English, parse it, and check that the
     * expected formula comes back as one of the best readings. SAME: another relation prints
     * exactly this English. ALT: the sentence is also a rendering of a different template,
     * which ranks higher with these (deliberately type-blind) filler words. FAIL: the expected
     * formula is not found. Side effect: prints one line per case and a summary.
     *
     * @param grammar the grammar
     */
    static void selftest(Grammar grammar) {
        String[][] pool = {
            {"Crater", "crater"}, {"Leech", "leech"}, {"ConnectiveTissue", "connective tissue"},
            {"Decibel", "decibel"}, {"StraightLine", "straight line"}};
        Parser parser = new Parser(grammar).allowUnknownTerms(false).maxResults(50);

        // Cases to run, and which relations print the very same English.
        /**
         * One selftest case: the template, the polarity, the English written and the formula
         * expected.
         */
        record Case(Template template, boolean negated, String english, String expected) {}
        List<Case> cases = new ArrayList<>();
        java.util.Map<String, java.util.Set<String>> sameEnglish = new java.util.HashMap<>();
        for (Template template : grammar.templates()) {
            if (template.isFunction()) continue;
            java.util.SortedSet<Integer> printed = printedArgs(template);
            if (printed.isEmpty()) continue;
            List<String> phrases = new ArrayList<>();
            List<String> syms = new ArrayList<>();
            for (int index = 0; index < printed.last(); index++) {
                phrases.add(pool[index % pool.length][1]);
                syms.add(printed.contains(index + 1) ? pool[index % pool.length][0] : "?ARG" + (index + 1));
            }
            String atom = "(" + template.relation + " " + String.join(" ", syms) + ")";
            for (boolean negated : new boolean[]{false, true}) {
                if (!Grammar.usable(template, negated)) continue;
                String english = render(template, negated, phrases);
                cases.add(new Case(template, negated, english, negated ? "(not " + atom + ")" : atom));
                sameEnglish.computeIfAbsent(english, key -> new java.util.HashSet<>()).add(template.relation);
            }
        }
        int pass = 0, shared = 0, lower = 0, fail = 0;
        for (Case test : cases) {
            List<Parser.Result> results = parser.parse(test.english);
            boolean top = !results.isEmpty() && results.stream()
                .filter(result -> result.score == results.get(0).score).anyMatch(result -> result.kif.equals(test.expected));
            boolean among = results.stream().anyMatch(result -> result.kif.equals(test.expected));
            String status;
            if (top) { status = "PASS"; pass++; }
            else if (among && sameEnglish.get(test.english).size() > 1) { status = "SAME"; shared++; }
            else if (among) { status = "ALT "; lower++; }
            else { status = "FAIL"; fail++; }
            System.out.printf("%s %-60s => %s%s%n", status, test.english, results.isEmpty() ? "(none)" : results.get(0).kif,
                              status.startsWith("ALT") ? "   (" + test.expected + " ranked lower)" : "");
        }
        System.out.printf("%d passed, %d share their wording with another relation, %d read better as another"
                          + " template (the expected reading is among the alternatives in both cases), %d failed%n",
                          pass, shared, lower, fail);
    }
}
