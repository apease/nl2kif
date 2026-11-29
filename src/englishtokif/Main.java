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
 * Command line entry point.
 *
 *   build OUT.grammar FILE...           compile KIF files (e.g. Merge.kif) into a grammar
 *   translate GRAMMAR [-t TERMS]... [-n N] [--strict] [SENTENCE...]
 *                                       translate sentences (or stdin, one per line)
 *   selftest GRAMMAR                    generate English from every template and parse it back
 *   chat GRAMMAR                         assert statements to sigma-rs and ask it questions, in English
 *   status GRAMMAR [TESTFILE...]        translate the test problems and write an HTML status page
 *   dump GRAMMAR                        print the state graph
 */
public class Main {

    static final Predicate<String> ENGLISH = lang -> lang.startsWith("English");

    public static void main(String[] args) throws IOException {
        args = Progress.parseArgs(args);
        if (args.length >= 1 && (args[0].equals("--version") || args[0].equals("version"))) {
            System.out.println("nl2kif " + VERSION);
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
            case "status" -> TestStatus.main(args);
            case "chat" -> Chat.main(args);
            case "dump" -> System.out.print(loadGrammar(Path.of(args[1])).describe());
            default -> { usage(); System.exit(1); }
        }
    }

    static String abbreviate(String s, int n) { return s.length() <= n ? s : s.substring(0, n - 3) + "..."; }

    /** Verbosity 2: the readings found and the ProcessTypes rejections; 3: all of them. */
    static void reportReadings(List<Parser.Result> rs, List<String> rejections) {
        if (Progress.verbosity() < 2) return;
        Progress.log(2, rs.size() + (rs.size() == 1 ? " reading" : " readings"));
        int k = Progress.verbosity() >= 3 ? rs.size() : Math.min(5, rs.size());
        for (int i = 0; i < k; i++) Progress.log(2, String.format("  %d. [%.1f] %s", i + 1, rs.get(i).score, rs.get(i).kif));
        int m = Progress.verbosity() >= 3 ? rejections.size() : Math.min(3, rejections.size());
        for (int i = 0; i < m; i++) Progress.log(2, "  rejected: " + rejections.get(i));
        if (m < rejections.size()) Progress.log(2, "  (" + (rejections.size() - m) + " more rejections in the log)");
    }

    /** Load a grammar file under a spinner. */
    static Grammar loadGrammar(Path file) throws IOException {
        try (Progress.Task t = Progress.start("loading grammar " + file.getFileName())) {
            Grammar g = Grammar.load(file);
            Progress.log(2, "grammar: " + g.taxonomy.size() + " typed terms");
            loadPreferences(g, file);
            return g;
        }
    }

    /**
     * data/word-preferences.csv (in the working directory or next to the
     * grammar): PHRASE,SYMBOL,PRIOR lines that set a word sense's prior, read
     * every time the grammar is loaded, so no rebuild is needed.
     */
    static void loadPreferences(Grammar g, Path grammarFile) throws IOException {
        Path parent = grammarFile.toAbsolutePath().getParent();
        for (Path c : new Path[]{Path.of("data", "word-preferences.csv"),
                                 parent == null ? null : parent.resolve("data/word-preferences.csv")}) {
            if (c == null || !java.nio.file.Files.isRegularFile(c)) continue;
            int n = 0;
            for (String line : java.nio.file.Files.readAllLines(c)) {
                String l = line.strip();
                if (l.isEmpty() || l.startsWith("#")) continue;
                String[] f = l.split("\\s*,\\s*");
                if (f.length < 2) continue;
                g.preferTerm(f[1], f[0], f.length > 2 ? Double.parseDouble(f[2]) : 1.5);
                n++;
            }
            Progress.log(1, n + " word preferences from " + c);
            return;
        }
    }

    static void usage() {
        System.err.println("""
            usage: [-v | -vv | -vvv | --verbosity N] COMMAND ...
              --verbosity 0..3 (any command; -v, -vv, -vvv): 0 the usual messages, with a spinner
                               during long operations; 1 timings and choices; 2 commands run,
                               readings and rejections; 3 everything sent to and from sigma-rs and the LLM
              chat GRAMMAR [--name NAME] [--sigma PATH] [--sigma-db DIR] [--prover NAME]
                   [--prover-timeout S] [--tense ...] [--llm SPEC]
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
              dump GRAMMAR                     print the state transition graph""");
    }

    /**
     * Files to read: each argument is a .kif file, or a directory whose
     * top-level .kif files are all read (except the tiny*.kif test versions
     * of SUMO, which repeat Merge.kif in cut-down form).
     */
    static List<Path> kifFiles(String[] args, int from) throws IOException {
        List<Path> out = new ArrayList<>();
        for (int i = from; i < args.length; i++) {
            Path p = Path.of(args[i]);
            if (java.nio.file.Files.isDirectory(p)) {
                try (var st = java.nio.file.Files.list(p)) {
                    st.filter(f -> f.getFileName().toString().endsWith(".kif"))
                      .filter(f -> !f.getFileName().toString().startsWith("tiny"))
                      .sorted().forEach(out::add);
                }
            } else out.add(p);
        }
        return out;
    }

    static void build(String[] args) throws IOException {
        KifReader r = new KifReader(ENGLISH);
        // --wordnet DIR: WordNet mapping directory; default: a WordNetMappings
        // directory inside any directory argument. --no-wordnet: skip WordNet.
        List<String> rest = new ArrayList<>();
        Path wordnet = null;
        boolean noWordnet = false, development = false;
        for (int i = 2; i < args.length; i++) {
            if (args[i].equals("--wordnet")) wordnet = Path.of(args[++i]);
            else if (args[i].equals("--no-wordnet")) noWordnet = true;
            else if (args[i].equals("--development")) development = true;
            else {
                rest.add(args[i]);
                Path wn = Path.of(args[i]).resolve("WordNetMappings");
                if (wordnet == null && java.nio.file.Files.isDirectory(wn)) wordnet = wn;
            }
        }
        // the knowledge base's files: a SUMO directory's (with --development, also its development/
        // folder), and any .kif files named; recorded in the grammar so that sigma-rs can be kept in step
        List<KbFiles.Entry> entries = new ArrayList<>();
        for (String a : rest) {
            Path p = Path.of(a);
            if (java.nio.file.Files.isDirectory(p)) entries.addAll(KbFiles.sumo(p, development));
            else entries.add(KbFiles.entry("project", p));
        }
        List<Path> files = new ArrayList<>();
        for (KbFiles.Entry e : entries) files.add(e.path());
        try (Progress.Task t = Progress.start("reading " + files.size() + " .kif files")) {
            int k = 0;
            for (Path f : files) {
                t.update(f.getFileName() + " (" + (++k) + "/" + files.size() + ")");
                Progress.log(2, "reading " + f);
                r.read(f);
            }
        }
        for (String w : r.warnings) System.err.println("warning: " + w);
        Grammar g;
        try (Progress.Task t = Progress.start("compiling the template graph")) { g = Grammar.fromReader(r); }
        List<String> leftOut = new ArrayList<>();
        for (Template t : r.templates)
            for (boolean neg : new boolean[]{false, true})
                if (!Grammar.usable(t, neg) && (!neg || t.hasNegatedForm()) && !(neg && t.isFunction()))
                    leftOut.add(t.relation + (neg ? " (negated)" : "") + " \"" + t.source + "\"");
        if (!leftOut.isEmpty())
            System.err.println("note: " + leftOut.size() + " template forms print no words besides their"
                               + " arguments and were left out, e.g. " + leftOut.get(0));
        int generated = g.addDefaultPhrases();
        WordNet.Stats wn = null;
        if (wordnet != null && !noWordnet)
            try (Progress.Task t = Progress.start("loading WordNet mappings from " + wordnet)) { wn = WordNet.load(wordnet, g); }
        g.setKbFiles(entries, development);
        try (Progress.Task t = Progress.start("writing " + args[1])) { g.save(Path.of(args[1])); }
        System.out.printf("Read %d files: %d format, %d termFormat, %d instance, %d subclass, %d subAttribute,"
                          + " %d subrelation, %d domain/domainSubclass, %d range/rangeSubclass statements%n",
                          files.size(), r.templates.size(), r.terms.size(), r.instances.size(), r.subclasses.size(),
                          r.subAttributes.size(), r.subrelations.size(), r.domains.size(), r.ranges.size());
        System.out.printf("Wrote %s: %d templates, %d states, %d term phrases (%d generated from symbol names),"
                          + " %d typed terms%n",
                          args[1], g.templates().size(), g.states().size(), g.lexicon().size(), generated,
                          g.taxonomy.size());
        if (wn != null)
            System.out.printf("WordNet (%s): %d noun sense phrases, %d new named individuals, %d verbs, %d adjectives,"
                              + " %d adverbs, %d first names; %d noun complement mappings and %d senses without a"
                              + " mapping unused; %d stopwords get no noun/adjective/adverb senses%n",
                              wordnet, wn.nounPhrases(), wn.individuals(), wn.verbs(), wn.adjectives(), wn.adverbs(),
                              wn.firstNames(), wn.skippedComplementNouns(), wn.unmappedSenses(), wn.stopwords());
    }

    static void translate(String[] args) throws IOException {
        Grammar g = loadGrammar(Path.of(args[1]));
        int n = 1;
        boolean strict = false, named = false, noVampireQa = false;
        Path kifOutFile = null;
        String kifSource = null;
        String vampirePath = null, vampireOptions = null;
        Parser.TenseMode tense = Parser.TenseMode.IGNORE;
        java.time.LocalDateTime clock = null;
        String processTypesArg = null;
        Path logFile = Path.of("translation.log");
        String llmSpec = null, llmUrl = null;
        Path llmPrompt = null;
        Simplifier.Mode simplify = Simplifier.Mode.AUTO;
        int llmAttempts = 3, llmTimeout = 120;
        String sigmaExe = "sumo", prover = null;
        List<String> sigmaArgs = new ArrayList<>();
        Path transcriptFile = Transcript.defaultFile();
        boolean ask = true;
        List<String> sentences = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "-t" -> {
                    KifReader r = new KifReader(ENGLISH);
                    for (Path f : kifFiles(new String[]{args[++i]}, 0)) r.read(f);
                    for (String w : r.warnings) System.err.println("warning: " + w);
                    g.addAll(r);
                    g.addDefaultPhrases();
                }
                case "-n" -> n = Integer.parseInt(args[++i]);
                case "--strict" -> strict = true;
                case "--named-individuals" -> named = true;
                case "--vampire" -> vampirePath = args[++i];
                case "--vampire-options" -> vampireOptions = args[++i];
                case "--no-vampire-qa" -> noVampireQa = true;
                case "--tense" -> tense = Parser.TenseMode.valueOf(args[++i].toUpperCase());
                case "--now" -> clock = java.time.LocalDateTime.parse(args[++i]);
                case "--process-types" -> processTypesArg = args[++i];
                case "--log" -> logFile = Path.of(args[++i]);
                case "--kif-out" -> kifOutFile = Path.of(args[++i]);
                case "--source" -> kifSource = args[++i];
                case "--llm" -> llmSpec = args[++i];
                case "--llm-url" -> llmUrl = args[++i];
                case "--llm-prompt" -> llmPrompt = Path.of(args[++i]);
                case "--llm-attempts" -> llmAttempts = Integer.parseInt(args[++i]);
                case "--llm-timeout" -> llmTimeout = Integer.parseInt(args[++i]);
                case "--simplify" -> simplify = Simplifier.Mode.valueOf(args[++i].toUpperCase());
                case "--validate" -> validate = true;
                case "--validate-candidates" -> candidates = Integer.parseInt(args[++i]);
                case "--check-consistency" -> checkConsistency = true;
                case "--prover" -> prover = args[++i];
                case "--prover-timeout" -> proverTimeout = Integer.parseInt(args[++i]);
                case "--sigma" -> sigmaExe = args[++i];
                case "--sigma-db" -> { sigmaArgs.add("--db"); sigmaArgs.add(args[++i]); }
                case "--sigma-arg" -> sigmaArgs.add(args[++i]);
                case "--transcript" -> transcriptFile = Path.of(args[++i]);
                case "--no-transcript" -> transcriptFile = null;
                case "--no-ask" -> ask = false;
                default -> {
                    if (args[i].startsWith("--") && args[i].length() > 2) {   // a mistyped or unknown option is not a sentence
                        System.err.println("translate: unknown option " + args[i] + " (see the usage: java englishtokif.Main)");
                        System.exit(2);
                    }
                    sentences.add(args[i]);
                }
            }
        }
        ProcessTypes pt = loadProcessTypes(processTypesArg, Path.of(args[1]));
        shown = n;
        String backend = null;
        if (validate || checkConsistency) {
            try {
                if (prover != null) backend = SigmaRs.backendName(prover);
            } catch (IllegalArgumentException e) {
                System.err.println("error: " + e.getMessage());
                System.exit(2);
            }
            // the constant Now of --tense now is declared in data/tense.kif, which SUMO lacks
            // the same .kif files as the grammar: SUMO's in the database, the project's with -f
            SigmaSync.ensureOrExit(sigmaExe, sigmaArgs, g);
            sigmaArgs.addAll(SigmaRs.projectFiles(g, Path.of(args[1])));
            sigma = new SigmaRs(sigmaExe, sigmaArgs, backend, proverTimeout);
            System.err.println("checking with sigma-rs: " + sigma.describe()
                + (validate ? "; validate up to " + candidates + " readings" : "")
                + (checkConsistency ? "; contradiction check with " + (prover == null ? "its default prover" : prover)
                                      + ", " + proverTimeout + " s" : ""));
        }
        Parser p = new Parser(g).allowUnknownTerms(!strict).maxResults(validate ? Math.max(n, candidates) : n).tenseMode(tense).clock(clock).processTypes(pt).namedIndividuals(named);
        if (sigma != null) VampireQa.configure(sigma, vampirePath, vampireOptions, noVampireQa, backend, p);
        Simplifier simplifier = null;
        if (llmSpec != null) {
            LlmClient llm;
            try {
                llm = LlmClient.of(llmSpec, llmUrl, java.time.Duration.ofSeconds(llmTimeout));
            } catch (IllegalArgumentException e) {
                System.err.println("error: " + e.getMessage());
                System.exit(2);
                return;
            }
            simplifier = new Simplifier(llm, p, Simplifier.loadPrompt(llmPrompt, Path.of(args[1])))
                .mode(simplify).maxAttempts(llmAttempts);
            System.err.println("simplifying with " + llm.describe() + " (" + simplify.name().toLowerCase() + ")");
            if (validate && sigma != null) {      // a rewrite that sigma-rs rejects is not good enough: ask again
                Parser vp = p;
                simplifier.validator(r -> sigmaProblems(vp, sigma.validate(r.kif), r.kif));
            }
        }
        if (transcriptFile != null) {
            // the options needed to replay these translations as tests
            List<String> o = new ArrayList<>(List.of("--tense", tense.name().toLowerCase()));
            if (tense == Parser.TenseMode.CLOCK)
                o.addAll(List.of("--now", (clock != null ? clock : java.time.LocalDateTime.now()).withSecond(0).withNano(0).toString()));
            if (strict) o.add("--strict");
            if (named) o.add("--named-individuals");
            if (processTypesArg != null)
                o.addAll(List.of("--process-types", processTypesArg.equalsIgnoreCase("none") ? "none"
                                                     : Path.of(processTypesArg).toAbsolutePath().toString()));
            transcript = new Transcript(transcriptFile, String.join(" ", o), ask && kifOutFile == null ? Transcript.forTerminal(STDIN) : null);
        }
        try (java.io.PrintWriter log = new java.io.PrintWriter(java.nio.file.Files.newBufferedWriter(logFile))) {
            log.println("# English -> SUO-KIF translation log, " + java.time.LocalDateTime.now().withNano(0));
            log.println("# ProcessTypes: " + (pt == null ? "none (case roles unrestricted)"
                        : pt.file + " (" + pt.rowCount() + " rows, " + pt.processCount() + " processes)"));
            log.println("# sigma-rs: " + (sigma == null ? "none" : sigma.describe()
                        + (validate ? ", validate" : "") + (checkConsistency ? ", contradiction check" : "")));
            log.println("# Simplifier: " + (simplifier == null ? "none"
                        : simplifier.llm().describe() + ", " + simplify.name().toLowerCase() + ", up to "
                          + llmAttempts + " attempts"));
            if (kifOutFile != null) {
                List<String> settings = new ArrayList<>(List.of("--tense " + tense.name().toLowerCase()));
                settings.add("knowledge base: " + g.kbFiles().size() + " .kif files"
                             + (g.development() ? ", with SUMO's development/" : ", SUMO without development/"));
                if (named) settings.add("--named-individuals");
                if (validate) settings.add("--validate");
                if (simplifier != null) settings.add("--llm " + simplifier.llm().describe());
                kifOut = new KifOut(kifOutFile, kifSource, String.join("; ", settings));
            }
            currentParser = p;
            try {
                translateAll(p, simplifier, sentences, log);
            } finally {
                if (kifOut != null) {
                    String summary = kifOut.summary();
                    kifOut.close();
                    System.err.println("SUO-KIF written to " + kifOutFile + " (" + summary + ")");
                    kifOut = null;
                }
            }
        }
        System.err.println("log written to " + logFile);
        if (transcript != null && transcript.summary() != null) System.err.println(transcript.summary());
    }

    /** This version of NL2KIF: printed by --version and in .kif files, to tell an old build from a new one. */
    static final String VERSION = "2026-11-28.13 (english-alt.kif: alternate wordings of english_format.kif, checked)";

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

    /**
     * The ProcessTypes sheet to use: the --process-types file; "none" for no
     * restriction; by default data/ProcessTypes.csv in the working directory
     * or next to the grammar file, if there is one.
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
            for (Path c : new Path[]{Path.of("data", "ProcessTypes.csv"), parent == null ? null : parent.resolve("data/ProcessTypes.csv")})
                if (c != null && java.nio.file.Files.exists(c)) { file = c; break; }
        }
        if (file == null) return null;
        ProcessTypes pt;
        try (Progress.Task t = Progress.start("loading ProcessTypes " + file.getFileName())) { pt = ProcessTypes.load(file); }
        System.err.println("ProcessTypes: " + pt.rowCount() + " rows for " + pt.processCount() + " processes from " + file);
        return pt;
    }

    static void translateAll(Parser p, Simplifier simplifier, List<String> sentences, java.io.PrintWriter log)
            throws IOException {
        if (sentences.isEmpty()) {
            BufferedReader in = STDIN;
            boolean prompt = transcript != null && Transcript.stdinIsTerminal();
            typedAtPrompt = prompt;
            String line;
            while (true) {
                if (prompt) { System.out.print("> "); System.out.flush(); }
                if ((line = in.readLine()) == null) { if (prompt) System.out.println(); break; }
                if (!line.isBlank()) translateLine(p, simplifier, line, log);
            }
        } else {
            for (String s : sentences) translateLine(p, simplifier, s, log);
        }
    }

    /**
     * One input line. With --kif-out, a line "ORIGINAL<TAB>TEXT" gives the
     * sentence as it appears in the source (written to the .kif file as a
     * comment) and the text to translate; otherwise the line is both.
     */
    static void translateLine(Parser p, Simplifier simplifier, String line, java.io.PrintWriter log) {
        String text = line;
        if (kifOut != null) {
            int tab = line.indexOf('\t');
            String original = tab < 0 ? line : line.substring(0, tab);
            text = tab < 0 ? line : line.substring(tab + 1);
            kifOut.begin(original, text);
            if (text.isBlank()) { kifOut.untranslated(original, "nothing left to translate after clean-up", List.of()); kifOut.end(); return; }
        }
        try {
            translateOne(p, simplifier, text, log);
        } catch (RuntimeException e) {
            System.err.println("error translating \"" + text + "\": " + e);
            if (kifOut != null) kifOut.untranslated(text, "the translator failed: " + e, List.of());
        }
        if (kifOut != null) kifOut.end();
    }

    static void translateOne(Parser p, Simplifier simplifier, String sentence, java.io.PrintWriter log) {
        if (Questions.looksLikeQuestion(sentence) && Questions.rewrite(sentence).kind() != Questions.Kind.NOT_A_QUESTION) {
            question(p, simplifier, sentence, log);
            return;
        }
        if (simplifier == null) { show(p, sentence, log); return; }
        Simplifier.Outcome o = simplifier.process(sentence);
        currentInput = sentence;
        System.out.println(sentence);
        log.println();
        log.println("== " + sentence);
        int n = 0;
        for (int i = 0; i < o.attempts().size(); i++) {
            Simplifier.Attempt a = o.attempts().get(i);
            boolean asGiven = i == 0 && a.text().equals(sentence);
            log.println("   " + (asGiven ? "as given" : "LLM rewrite " + (++n)) + ": " + a.text().replace("\n", " / ")
                        + (a == o.chosen() ? "   <- used" : ""));
            for (String pr : a.problems()) log.println("      problem: " + pr);
        }
        if (o.error() != null) {
            log.println("   LLM error: " + o.error());
            System.err.println("LLM error: " + o.error());
        }
        if (kifOut != null && o.simplified()) kifOut.simplified(sentence, o.chosen().text().replace("\n", " "));
        if (kifOut != null && o.error() != null) kifOut.note(sentence, "LLM error: " + o.error());
        if (o.simplified()) System.out.println("  simplified: " + o.chosen().text().replace("\n", " "));
        else if (o.attempts().stream().anyMatch(a -> a != o.chosen()) || o.error() != null) {
            System.out.println("  (kept as given: no rewrite read better)");
            log.println("   kept as given: no rewrite read better");
        }
        for (Simplifier.Parsed s : o.chosen().sentences()) {
            if (o.chosen().sentences().size() > 1) {
                if (kifOut != null) kifOut.part(s.sentence());
                System.out.println("  " + s.sentence());
                log.println("   -- " + s.sentence());
            }
            emit(s.sentence(), s.results(), s.rejections(), log);
        }
        currentInput = null;
        log.flush();
    }

    static void show(Parser p, String sentence, java.io.PrintWriter log) {
        List<Parser.Result> rs;
        try (Progress.Task t = Progress.start("translating \"" + abbreviate(sentence, 40) + "\"")) { rs = p.parse(sentence); }
        reportReadings(rs, p.rejections());
        if (!typedAtPrompt) System.out.println(sentence);      // typed at the "> " prompt: already on screen
        log.println();
        log.println("== " + sentence);
        emit(sentence, rs, p.rejections(), log);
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

    /**
     * Print and log the readings of one sentence. With --validate the first
     * `candidates` readings are checked by sigma-rs and reordered: fewest
     * errors first, then fewest warnings, then the parser's own ranking. With
     * --check-consistency the chosen reading goes to a theorem prover.
     */
    static void emit(String sentence, List<Parser.Result> rs, List<String> rejections, java.io.PrintWriter log) {
        if (rejections.isEmpty()) log.println("   no interpretation rejected by ProcessTypes");
        for (String m : rejections) log.println("   " + m);
        if (rs.isEmpty()) {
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
                Transcript.Judgement j = transcript.record(sentence, currentInput, List.of());
                if (j.correction() != null) remember(sentence, j.correction());
            }
            return;
        }
        List<Parser.Result> order = new ArrayList<>(rs);
        Map<Parser.Result, SigmaRs.Validation> checked = new HashMap<>();
        if (validate && sigma != null) {
            int k = Math.min(Math.max(candidates, 1), rs.size());
            for (int i = 0; i < k; i++) {
                SigmaRs.Validation v = sigma.validate(rs.get(i).kif);
                checked.put(rs.get(i), v);
                log.println("   sigma-rs validate, reading " + (i + 1) + ": "
                            + (v.ran() ? v.summary() : "not validated: " + v.failure()) + "   " + rs.get(i).kif);
                for (String d : v.messages()) log.println("      " + d);
                if (!v.ran()) {
                    System.err.println("sigma-rs: " + v.failure());
                    break;                                        // the tool is not working: don't try the rest
                }
            }
            List<Parser.Result> ranked = new ArrayList<>(order.subList(0, Math.min(k, order.size())));
            ranked.sort(Comparator.comparingInt((Parser.Result r) -> badness(checked.get(r), 0))
                                  .thenComparingInt(r -> badness(checked.get(r), 1)));   // stable: parser order breaks ties
            for (int i = 0; i < ranked.size(); i++) order.set(i, ranked.get(i));
            if (order.get(0) != rs.get(0)) {
                int was = rs.indexOf(order.get(0)) + 1;
                log.println("   sigma-rs chose reading " + was + " over the parser's first choice");
            }
        }
        if (validate && sigma != null && !checked.isEmpty()) {
            // a reading sigma-rs rejects (errors, or terms it does not know) is not a translation
            List<Parser.Result> passing = new ArrayList<>();
            List<String> why = new ArrayList<>();
            for (Parser.Result r : order) {
                SigmaRs.Validation v = checked.get(r);
                List<String> pr = v == null ? List.of() : sigmaProblems(currentParser, v, r.kif);
                if (v != null && !v.ran()) { passing = new ArrayList<>(order); why.clear(); break; }   // sigma-rs not working
                if (pr.isEmpty() && v != null) passing.add(r);
                else if (v != null && why.isEmpty()) why.addAll(pr);
            }
            if (passing.isEmpty()) {
                System.out.println("  => rejected by sigma-rs: " + String.join("; ", why));
                log.println("   result: no reading sigma-rs accepts: " + String.join("; ", why));
                if (kifOut != null) kifOut.untranslated(sentence, "every reading was rejected by sigma-rs: " + String.join("; ", why), rejections);
                if (transcript != null) transcript.record(sentence, currentInput, List.of());
                return;
            }
            order = passing;
        }
        List<Parser.Result> displayed = order.subList(0, Math.min(shown, order.size()));
        for (int i = 0; i < displayed.size(); i++) {
            Parser.Result r = displayed.get(i);
            SigmaRs.Validation v = checked.get(r);
            System.out.println("  " + (displayed.size() > 1 ? (i + 1) + " " : "") + "=> " + r
                               + (v == null ? "" : "   {sigma-rs: " + v.summary() + "}"));
        }
        Parser.Result best = order.get(0);
        log.println("   result: " + best.kif);
        if (kifOut != null) kifOut.translated(sentence, best, checked.get(best), rejections, rs.size());
        if (checkConsistency && sigma != null) {
            SigmaRs.Consistency c = sigma.checkConsistency(best.kif, sentence);
            switch (c.verdict()) {
                case CONTRADICTION -> {
                    System.out.println("  !! contradicts SUMO: " + c.detail());
                    log.println("   consistency: CONTRADICTION with SUMO");
                    int n = 0;
                    for (List<SigmaRs.Axiom> axioms : c.contradictions()) {
                        log.println("      contradiction " + (++n) + ", from:");
                        for (SigmaRs.Axiom a : axioms) {
                            log.println("         " + a);
                            System.out.println("       " + a);
                        }
                    }
                }
                case NO_CONTRADICTION_FOUND -> {
                    System.out.println("  consistency: " + c.detail());
                    log.println("   consistency: " + c.detail());
                }
                case ERROR -> {
                    System.err.println("sigma-rs: " + c.detail());
                    log.println("   consistency: not checked: " + c.detail());
                }
            }
        }
        Transcript.Judgement j = transcript == null ? Transcript.Judgement.NOT_ASKED
                                 : transcript.record(sentence, currentInput, new ArrayList<>(displayed));
        if (!j.asked()) remember(sentence, best.kif);                       // not judged: the translation stands
        else if (j.correction() != null) remember(sentence, j.correction());
        else if (!j.correct().isEmpty()) remember(sentence, displayed.get(j.correct().get(0) - 1).kif);
        else log.println("   not remembered for questions: the user said the translation is wrong");
    }

    // ------------------------------------------------------------------ questions, answered from this session's statements

    /** The statements translated in this run, {English, SUO-KIF}: what questions are answered from (with SUMO). */
    static final List<String[]> session = new ArrayList<>();
    private static Path sessionFile;

    static void remember(String english, String kif) {
        if (kif.matches("(?s).*\\?(WHO|WHAT|WHERE|WHEN)\\b.*")) return;     // a question's form, not a statement
        session.add(new String[]{english, kif});
    }

    /** The session's statements as a KIF file for the prover (null if there are none). */
    private static Path sessionKif() throws IOException {
        if (session.isEmpty()) return null;
        if (sessionFile == null) {
            sessionFile = java.nio.file.Files.createTempFile("nl2kif-session-", ".kif");
            sessionFile.toFile().deleteOnExit();
        }
        Answerer.writeFacts(sessionFile, session);
        return sessionFile;
    }

    /**
     * A question: read as questions are in chat mode (never simplified into a
     * statement), shown as its conjecture, and, with sigma-rs, answered from
     * SUMO and the statements translated earlier in this session.
     */
    static void question(Parser p, Simplifier simplifier, String sentence, java.io.PrintWriter log) {
        if (!typedAtPrompt) System.out.println(sentence);
        log.println();
        log.println("== " + sentence + "   (question)");
        Questions.Rewrite rw = Questions.rewrite(sentence);
        if (rw.kind() == Questions.Kind.UNSUPPORTED) {
            if (kifOut != null) kifOut.untranslated(sentence, "a question that is not supported: " + rw.message(), List.of());
            System.out.println("  " + rw.message());
            log.println("   not supported: " + rw.message());
            log.flush();
            return;
        }
        List<Questions.Reading> rs = Questions.readings(p, rw, 3);
        String asked = sentence;
        if (rs.isEmpty() && simplifier != null) {
            Simplifier.Outcome o = simplifier.process(sentence);
            for (Simplifier.Attempt a : o.attempts())
                log.println("   " + (a.text().equals(sentence) ? "as given" : "LLM rewrite") + ": " + a.text().replace("\n", " / ")
                            + (a == o.chosen() ? "   <- used" : "") + (a.problems().isEmpty() ? "" : "   (" + String.join("; ", a.problems()) + ")"));
            if (o.error() != null) { log.println("   LLM error: " + o.error()); System.err.println("LLM error: " + o.error()); }
            if (o.simplified()) {
                Questions.Rewrite rw2 = Questions.rewrite(o.chosen().text());
                List<Questions.Reading> rs2 = rw2.kind() == rw.kind() ? Questions.readings(p, rw2, 3) : List.of();
                if (!rs2.isEmpty()) {
                    rw = rw2; rs = rs2; asked = o.chosen().text();
                    System.out.println("  simplified: " + asked);
                }
            }
        }
        if (rs.isEmpty()) {
            List<String> unknown = p.unknownWords();
            System.out.println("  => no reading of the question" + (unknown.isEmpty() ? "" : " (not in the lexicon: " + String.join(", ", unknown) + ")"));
            if (kifOut != null) kifOut.untranslated(sentence, "a question with no reading" + (unknown.isEmpty() ? "" : "; not in the lexicon: " + String.join(", ", unknown)), List.of());
            log.println("   result: no reading");
            if (transcript != null) transcript.record(asked, asked.equals(sentence) ? null : sentence, List.of());
            log.flush();
            return;
        }
        // the conjectures, validated, best first
        List<Parser.Result> conj = new ArrayList<>();
        List<String> bodies = new ArrayList<>(), forms = new ArrayList<>();
        for (Questions.Reading r : rs) {
            String c = Questions.conjecture(p, rw, r.result().kif);
            String note = "";
            if (validate && sigma != null) {
                SigmaRs.Validation v = sigma.validate(c);
                log.println("   sigma-rs validate: " + (v.ran() ? v.summary() : "not validated: " + v.failure()) + "   " + c);
                if (v.ran() && v.errors() > 0) continue;            // a reading sigma-rs rejects is not asked
                if (v.ran()) note = "   {sigma-rs: " + v.summary() + "}";
            }
            conj.add(new Parser.Result(c, r.result().score, r.result().unknownTerms));
            bodies.add(r.result().kif);
            forms.add(r.sentence());
            log.println("   reading: \"" + r.sentence() + "\" => " + c);
            if (conj.size() <= Math.max(shown, 1))
                System.out.println("  " + (shown > 1 ? conj.size() + " " : "") + "=> " + c
                                   + "   [read as \"" + r.sentence() + "\"]" + note);
        }
        if (conj.isEmpty()) {
            System.out.println("  => every reading of the question fails sigma-rs's checks (see " + "the log)");
            log.flush();
            return;
        }
        if (kifOut != null) { kifOut.question(sentence, conj.get(0).kif, forms.get(0)); log.flush(); return; }
        if (sigma != null) answer(p, rw, conj, bodies, forms, log);
        else System.out.println("  (not answered: questions are answered from SUMO and this session's statements by sigma-rs;"
                                + " give --validate --sigma PATH, as ./start.sh does)");
        if (transcript != null)
            transcript.record(asked, asked.equals(sentence) ? null : sentence,
                              new ArrayList<>(conj.subList(0, Math.min(Math.max(shown, 1), conj.size()))));
        log.flush();
    }

    /** Ask the prover, from SUMO and this session's statements, and print the answer. */
    private static void answer(Parser p, Questions.Rewrite rw, List<Parser.Result> conj, List<String> bodies, List<String> forms,
                               java.io.PrintWriter log) {
        Path kb;
        try { kb = sessionKif(); } catch (IOException e) { System.out.println("  (not answered: " + e.getMessage() + ")"); return; }
        List<Answerer.Ask> asks = new ArrayList<>();
        for (int i = 0; i < conj.size(); i++)
            asks.add(new Answerer.Ask(forms.get(i), bodies.get(i), conj.get(i).kif,
                                      rw.kind() == Questions.Kind.WHEN ? Questions.whenDuringConjecture(p, bodies.get(i)) : null));
        String from = "SUMO" + (session.isEmpty() ? "" : " and the " + session.size() + " statement"
                                + (session.size() == 1 ? "" : "s") + " translated in this session");
        Answerer.Answer a = Answerer.answer(sigma, rw, asks, session, kb, proverTimeout, log);
        switch (a.kind()) {
            case YES, NO, VALUE -> System.out.println("  answer: " + a.text() + "   (proved from " + from + "; proof in the log)");
            case TIMEOUT -> System.out.println("  answer: unknown -- " + a.detail() + " (--prover-timeout S gives it longer)");
            case UNKNOWN -> System.out.println("  answer: unknown -- the prover found no proof from " + from);
            case ERROR -> System.out.println("  (not answered: " + a.detail() + ")");
        }
    }

    /**
     * Why sigma-rs rejects a reading: its errors, and the symbols it does not
     * know other than names the reading explains and the grammar's own lexicon
     * terms. Empty: accepted (or not checked).
     */
    static List<String> sigmaProblems(Parser p, SigmaRs.Validation v, String kif) {
        List<String> out = new ArrayList<>();
        if (v == null || !v.ran()) return out;
        if (v.errors() > 0) {
            List<String> ms = new ArrayList<>();
            for (String m : v.messages()) if (m.toLowerCase().contains("error")) ms.add(m.strip().split("\\R")[0]);
            out.add("sigma-rs found " + v.errors() + (v.errors() == 1 ? " error" : " errors")
                    + (ms.isEmpty() ? "" : ": " + String.join("; ", ms.subList(0, Math.min(2, ms.size())))));
        }
        List<String> unknown = new ArrayList<>();
        for (String sym : v.unknownSymbols())
            if (!kif.contains("\" " + sym + ")") && (p == null || !p.isLexiconTerm(sym))) unknown.add(sym);
        if (!unknown.isEmpty())
            out.add("sigma-rs's knowledge base has no term " + String.join(", ", unknown)
                    + ". Say that part with other, more common words, or leave it out.");
        return out;
    }

    /** Sort key: errors (field 0) or warnings (field 1); a reading that wasn't validated sorts after validated ones. */
    private static int badness(SigmaRs.Validation v, int field) {
        if (v == null || !v.ran()) return field == 0 ? 1_000_000 : 0;
        return field == 0 ? v.errors() : v.warnings();
    }

    /** English for a template with the given argument phrases (forward direction, as SigmaKEE does). */
    static String render(Template t, boolean negated, List<String> argPhrases) {
        StringBuilder sb = new StringBuilder();
        for (Template.Element e : t.expand(negated)) {
            if (sb.length() > 0) sb.append(' ');
            if (e.isList()) {
                sb.append(argPhrases.get(e.arg - 1)).append(' ').append(e.delim.equals(" ") ? "" : e.delim + " ")
                  .append(argPhrases.get(e.arg));
            } else if (e.isArg()) {
                sb.append(argPhrases.get(e.arg - 1)).append(e.optionalSuffix ? "" : e.suffix);
            } else sb.append(e.word);
        }
        return sb.toString();
    }

    /** Argument numbers a template actually prints, plus two list items. */
    static java.util.SortedSet<Integer> printedArgs(Template t) {
        java.util.SortedSet<Integer> s = new java.util.TreeSet<>();
        for (Template.Element e : t.expand(false)) {
            if (e.isList()) { s.add(e.arg); s.add(e.arg + 1); }
            else if (e.isArg()) s.add(e.arg);
        }
        return s;
    }

    /**
     * For every relation template, fill the slots with phrases of known
     * terms, render positive and negated English, parse it, and check that
     * the expected formula comes back as one of the top-ranked readings.
     * SAME: another relation prints exactly this English. ALT: the sentence
     * is also a rendering of a different template, which ranks higher with
     * these (deliberately type-blind) filler words. FAIL: expected formula not found.
     */
    static void selftest(Grammar g) {
        String[][] pool = {
            {"Crater", "crater"}, {"Leech", "leech"}, {"ConnectiveTissue", "connective tissue"},
            {"Decibel", "decibel"}, {"StraightLine", "straight line"}};
        Parser p = new Parser(g).allowUnknownTerms(false).maxResults(50);

        // Cases to run, and which relations print the very same English.
        record Case(Template t, boolean neg, String english, String expected) {}
        List<Case> cases = new ArrayList<>();
        java.util.Map<String, java.util.Set<String>> sameEnglish = new java.util.HashMap<>();
        for (Template t : g.templates()) {
            if (t.isFunction()) continue;
            java.util.SortedSet<Integer> printed = printedArgs(t);
            if (printed.isEmpty()) continue;
            List<String> phrases = new ArrayList<>();
            List<String> syms = new ArrayList<>();
            for (int i = 0; i < printed.last(); i++) {
                phrases.add(pool[i % pool.length][1]);
                syms.add(printed.contains(i + 1) ? pool[i % pool.length][0] : "?ARG" + (i + 1));
            }
            String atom = "(" + t.relation + " " + String.join(" ", syms) + ")";
            for (boolean neg : new boolean[]{false, true}) {
                if (!Grammar.usable(t, neg)) continue;
                String english = render(t, neg, phrases);
                cases.add(new Case(t, neg, english, neg ? "(not " + atom + ")" : atom));
                sameEnglish.computeIfAbsent(english, k -> new java.util.HashSet<>()).add(t.relation);
            }
        }
        int pass = 0, shared = 0, lower = 0, fail = 0;
        for (Case c : cases) {
            List<Parser.Result> rs = p.parse(c.english);
            boolean top = !rs.isEmpty() && rs.stream()
                .filter(r -> r.score == rs.get(0).score).anyMatch(r -> r.kif.equals(c.expected));
            boolean among = rs.stream().anyMatch(r -> r.kif.equals(c.expected));
            String status;
            if (top) { status = "PASS"; pass++; }
            else if (among && sameEnglish.get(c.english).size() > 1) { status = "SAME"; shared++; }
            else if (among) { status = "ALT "; lower++; }
            else { status = "FAIL"; fail++; }
            System.out.printf("%s %-60s => %s%s%n", status, c.english, rs.isEmpty() ? "(none)" : rs.get(0).kif,
                              status.startsWith("ALT") ? "   (" + c.expected + " ranked lower)" : "");
        }
        System.out.printf("%d passed, %d share their wording with another relation, %d read better as another"
                          + " template (the expected reading is among the alternatives in both cases), %d failed%n",
                          pass, shared, lower, fail);
    }
}
