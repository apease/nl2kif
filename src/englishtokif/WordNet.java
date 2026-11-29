package englishtokif;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads the WordNet 3.0 to SUMO mappings (WordNetMappings30-{noun,verb,adj,adv}.txt in the
 * WordNetMappings folder of the SUMO repository) into a grammar. WordNet is a dictionary
 * of English that groups word senses into sets of synonyms ("synsets").
 *
 * Each mapping line is a WordNet data-file record (synset number, words, pointers,
 * definition) with a SUMO term appended: &%Term followed by a mark.
 * <pre>
 *   =  the synset is equivalent to the term
 *   +  the synset is subsumed by the term (the term is more general)
 *   @  the synset is an instance of the term (an individual: "Paris" @ City)
 *   :  [  ]  the same three, for the complement of the term
 * </pre>
 * Verb synsets also list WordNet's sentence frames ("Somebody ----s somebody something" is
 * frame 14); each verb sense keeps the frames that apply to that word, and the parser uses
 * them to prefer senses that fit the structure of the clause.
 *
 * How likely each sense of a word is comes from index.sense (in the same folder): for each
 * word and part of speech, the number of times each sense was tagged in the SemCor corpus.
 * A word's prior for a SUMO term is the share of its sense weight on synsets mapped to that
 * term, with weight(sense) = tag count + 0.5 / sense number, so that untagged senses still
 * count, earlier (more frequent) ones more. The parser adds at most 0.5 x prior to a
 * reading, less than one argument type fit (1), so SUMO's domain and range constraints
 * override these guesses whenever they apply.
 *
 * Nouns: = and + senses become phrases for the term in the main lexicon; @ senses become a
 * new individual (the synset's first word, in CamelCase) that is an instance of the term.
 * If SUMO already has that symbol and it is an instance of the term (Einstein, a Man), the
 * phrase is added to it; if it is something else (Paris, Texas against SUMO's Paris), the
 * sense is not used. The complement mappings of nouns are not used. Verbs, adjectives and
 * adverbs go into separate lexicons, used by the parser's readings of events and
 * attributes. noun.exc and verb.exc supply irregular forms ("men" for man, "went" for go).
 * Words in stopwords.txt (and the parser's own grammar words) get no noun, adjective or
 * adverb senses: WordNet would otherwise read "a" as angstrom and "I" as iodine. Verbs keep
 * theirs. FirstNames.csv lists first names: the parser reads a capitalized first name (and
 * any capitalized words after it) as a person: (instance ?J Human) (names "John" ?J).
 *
 * Major method: {@link #load}, called by {@link Grammar} when it builds a grammar.
 */
public class WordNet {

    /**
     * The numbers of things loaded: noun phrases, new individuals, verbs, adjectives, adverbs,
     * noun complement mappings skipped, senses with no mapping, stopwords and first names.
     */
    public record Stats(int nounPhrases, int individuals, int verbs, int adjectives, int adverbs,
                        int skippedComplementNouns, int unmappedSenses, int stopwords, int firstNames) {}

    /**
     * One mapped synset: the SUMO term, the mark, the first word, all its words, and its verb
     * frames as {frame number, word number} pairs (word number 0: all words).
     */
    private record Synset(String term, char mark, String firstWord, List<String> words, List<int[]> frames) {
        //=======================================
        /**
         * The verb frames that apply to one word of the synset.
         *
         * @param lemma the word
         * @return a bit mask with bit n set for frame n
         */
        long framesFor(String lemma) {
            int wordNumber = words.indexOf(lemma.toLowerCase()) + 1;
            long mask = 0;
            for (int[] frame : frames) if (frame[1] == 0 || frame[1] == wordNumber) mask |= 1L << frame[0];
            return mask;
        }
    }

    private static final Pattern MAPPING = Pattern.compile("&%([A-Za-z0-9_-]+)([=+@:\\[\\]])\\s*$");

    //=======================================
    /**
     * Load the mappings, the sense counts, the stopwords, the irregular forms and the first
     * names from a folder into a grammar. Side effects: adds terms, senses, irregular forms,
     * first names and new individuals (in its taxonomy) to the grammar.
     *
     * @param dir the WordNetMappings folder
     * @param grammar the grammar being built
     * @return the numbers of things loaded
     * @throws IOException if a file cannot be read
     */
    public static Stats load(Path dir, Grammar grammar) throws IOException {
        Map<String, Synset> synsets = new HashMap<>();     // "offset:pos" -> mapping
        for (String[] fields : new String[][]{{"noun", "n"}, {"verb", "v"}, {"adj", "a"}, {"adv", "r"}})
            readMappings(dir.resolve("WordNetMappings30-" + fields[0] + ".txt"), fields[1].charAt(0), synsets);
        SenseTable table = readSenses(dir.resolve("index.sense"), synsets);
        java.util.Set<String> stop = readStopwords(dir.resolve("stopwords.txt"));
        Counts counts = new Counts();
        for (Map.Entry<String, Map<String, double[]>> entry : table.weights.entrySet())
            addSenses(entry.getKey(), entry.getValue(), table, stop, grammar, counts);
        readExceptions(dir.resolve("noun.exc"), 'n', grammar);
        readExceptions(dir.resolve("verb.exc"), 'v', grammar);
        int names = readFirstNames(dir.resolve("FirstNames.csv"), grammar);
        return new Stats(counts.nouns, counts.individuals, counts.verbs.size(), counts.adjectives.size(),
                         counts.adverbs.size(), counts.complementNouns, table.unmapped, stop.size(), names);
    }

    /**
     * The weights read from index.sense: for each word and part of speech, the weight on each
     * SUMO term and the total weight, the individuals' synsets, the verb frames, and the number
     * of senses with no mapping.
     */
    private static final class SenseTable {
        /** "pos:lemma" -> "term\tmark" -> summed weight. */
        final Map<String, Map<String, double[]>> weights = new LinkedHashMap<>();
        /** "pos:lemma" -> the total weight of the word's senses. */
        final Map<String, Double> totals = new HashMap<>();
        /** "pos:lemma\tterm\tmark" -> an individual's synset. */
        final Map<String, Synset> individuals = new HashMap<>();
        /** "pos:lemma\tterm\tmark" -> frame mask. */
        final Map<String, long[]> frames = new HashMap<>();
        int unmapped;
    }

    /**
     * The numbers of things added to the grammar so far, and the verbs, adjectives and adverbs
     * added.
     */
    private static final class Counts {
        int nouns, individuals, complementNouns;
        final java.util.Set<String> verbs = new java.util.HashSet<>(), adjectives = new java.util.HashSet<>(),
                                    adverbs = new java.util.HashSet<>();
    }

    //=======================================
    /**
     * Read index.sense and sum each word's sense weights by SUMO term, using the mappings.
     *
     * @param file the index.sense file
     * @param synsets the mapped synsets, keyed "number:part of speech"
     * @return the weights
     * @throws IOException if the file cannot be read
     */
    private static SenseTable readSenses(Path file, Map<String, Synset> synsets) throws IOException {
        SenseTable table = new SenseTable();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] fields = line.split(" ");
                if (fields.length < 4) continue;
                int percent = fields[0].indexOf('%');
                String lemma = fields[0].substring(0, percent);
                char pos = switch (fields[0].charAt(percent + 1)) {
                    case '1' -> 'n'; case '2' -> 'v'; case '3', '5' -> 'a'; case '4' -> 'r'; default -> '?';
                };
                if (pos == '?') continue;
                double value = Integer.parseInt(fields[3]) + 0.5 / Integer.parseInt(fields[2]);
                String key = pos + ":" + lemma;
                table.totals.merge(key, value, Double::sum);
                Synset synset = synsets.get(fields[1] + ":" + pos);
                if (synset == null) { table.unmapped++; continue; }
                String termKey = synset.term + "\t" + synset.mark;
                table.weights.computeIfAbsent(key, unused -> new LinkedHashMap<>())
                             .computeIfAbsent(termKey, unused -> new double[1])[0] += value;
                if (pos == 'v')
                    table.frames.computeIfAbsent(key + "\t" + termKey, unused -> new long[1])[0] |= synset.framesFor(lemma);
                if (synset.mark == '@') table.individuals.put(key + "\t" + termKey, synset);
            }
        }
        return table;
    }

    //=======================================
    /**
     * Read the stopwords: words that get no noun, adjective or adverb senses.
     *
     * @param file the stopwords.txt file (it may be missing)
     * @return the grammar's own grammar words and the words in the file, in lower case
     * @throws IOException if the file exists but cannot be read
     */
    private static java.util.Set<String> readStopwords(Path file) throws IOException {
        java.util.Set<String> stop = new java.util.HashSet<>(Grammar.STOPWORDS);
        if (Files.exists(file))
            for (String word : Files.readAllLines(file, StandardCharsets.ISO_8859_1))
                if (!word.isBlank()) stop.add(word.trim().toLowerCase());
        return stop;
    }

    //=======================================
    /**
     * Add one word's senses to the grammar: nouns as terms or individuals, other parts of
     * speech as WordNet senses with their priors and verb frames. A stopword gets no senses
     * unless it is a verb. Side effects: adds to the grammar and to the counts.
     *
     * @param key the word and its part of speech, "pos:lemma"
     * @param termWeights the weight on each "term\tmark"
     * @param table the weights, for the totals, individuals and frames
     * @param stop the stopwords
     * @param grammar the grammar being built
     * @param counts the numbers so far
     */
    private static void addSenses(String key, Map<String, double[]> termWeights, SenseTable table,
                                  java.util.Set<String> stop, Grammar grammar, Counts counts) {
        char pos = key.charAt(0);
        String lemma = key.substring(2);
        String phrase = Tokenizer.key(Tokenizer.tokenizeLower(lemma.replace('_', ' ')));
        double total = table.totals.get(key);
        if (pos != 'v' && stop.contains(phrase)) return;
        for (Map.Entry<String, double[]> entry : termWeights.entrySet()) {
            String[] termAndMark = entry.getKey().split("\t");
            String term = termAndMark[0];
            char mark = termAndMark[1].charAt(0);
            double prior = entry.getValue()[0] / total;
            String senseKey = key + "\t" + entry.getKey();
            if (pos == 'n') addNounSense(term, mark, phrase, prior, table.individuals.get(senseKey), grammar, counts);
            else {
                long[] frameMask = table.frames.get(senseKey);
                grammar.addWordNetSense(pos, phrase, new Grammar.WnSense(term, mark, prior, frameMask == null ? 0 : frameMask[0]));
                (pos == 'v' ? counts.verbs : pos == 'a' ? counts.adjectives : counts.adverbs).add(phrase);
            }
        }
    }

    //=======================================
    /**
     * Add one noun sense to the grammar: an equivalent or subsuming term gets the phrase; an
     * instance makes a new individual of the term, unless SUMO already has that symbol (then
     * the phrase is added to it if it is an instance of the term). Side effects: adds to the
     * grammar, possibly to its taxonomy, and to the counts.
     *
     * @param term the SUMO term
     * @param mark the mapping mark
     * @param phrase the noun phrase
     * @param prior the sense's share of the word's weight
     * @param individual the synset, for an instance mapping (null otherwise)
     * @param grammar the grammar being built
     * @param counts the numbers so far
     */
    private static void addNounSense(String term, char mark, String phrase, double prior, Synset individual,
                                     Grammar grammar, Counts counts) {
        if (mark == '=' || mark == '+') { grammar.addTerm(term, phrase, prior); counts.nouns++; }
        else if (mark == '@') {
            String name = camel(individual.firstWord);
            if (name.isEmpty()) return;
            if (grammar.taxonomy.isKnown(name)) {
                // an existing SUMO individual of the right kind: give it this phrase too
                if (grammar.taxonomy.isInstance(name, term)) grammar.addTerm(name, phrase, prior);
                return;                                     // otherwise a different thing by that name
            }
            grammar.taxonomy.addInstance(name, term);
            grammar.addTerm(name, phrase, prior);
            counts.individuals++;
        } else counts.complementNouns++;
    }

    //=======================================
    /**
     * Read the first names, each with its sex if given. Side effect: adds them to the grammar.
     *
     * @param file the FirstNames.csv file (it may be missing)
     * @param grammar the grammar being built
     * @return the number of names added
     * @throws IOException if the file exists but cannot be read
     */
    private static int readFirstNames(Path file, Grammar grammar) throws IOException {
        int names = 0;
        if (Files.exists(file))
            for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
                String[] cols = line.split(",");
                String name = cols[0].replace("\"", "").trim();
                if (name.isEmpty() || name.equals("name")) continue;
                grammar.addFirstName(name, cols.length > 1 ? cols[1].replace("\"", "").trim() : null);
                names++;
            }
        return names;
    }

    //=======================================
    /**
     * Read one mapping file. Side effect: adds the synsets to the map.
     *
     * @param file the WordNetMappings30-*.txt file
     * @param pos the part of speech: n, v, a or r
     * @param out the synsets, keyed "number:part of speech"
     * @throws IOException if the file cannot be read
     */
    private static void readMappings(Path file, char pos, Map<String, Synset> out) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || !Character.isDigit(line.charAt(0))) continue;
                Matcher match = MAPPING.matcher(line);
                if (!match.find()) continue;
                // offset lex_filenum ss_type w_cnt (word lex_id)* p_cnt (ptr offset pos src/tgt)* [f_cnt (+ f w)*] | gloss
                String[] fields = line.substring(0, line.indexOf(" | ") > 0 ? line.indexOf(" | ") : line.length()).split(" ");
                int wordCount = Integer.parseInt(fields[3], 16);
                List<String> words = new ArrayList<>();
                for (int word = 0; word < wordCount; word++) words.add(fields[4 + 2 * word].replaceAll("\\(.*\\)$", "").toLowerCase());
                String firstWord = fields[4].replaceAll("\\(.*\\)$", "");     // adjective markers: big(a)
                int field = 4 + 2 * wordCount;
                int pointerCount = Integer.parseInt(fields[field]);
                field += 1 + 4 * pointerCount;
                List<int[]> frames = new ArrayList<>();
                if (pos == 'v' && field < fields.length) {
                    int frameCount = Integer.parseInt(fields[field]);
                    for (int frame = 0; frame < frameCount; frame++)
                        frames.add(new int[]{Integer.parseInt(fields[field + 2 + 3 * frame]), Integer.parseInt(fields[field + 3 + 3 * frame], 16)});
                }
                out.put(fields[0] + ":" + pos, new Synset(match.group(1), match.group(2).charAt(0), firstWord, words, frames));
            }
        }
    }

    //=======================================
    /**
     * Read a file of irregular forms (each line: the form, then its base forms). Side effect:
     * adds them to the grammar.
     *
     * @param file the noun.exc or verb.exc file (it may be missing)
     * @param pos the part of speech: n or v
     * @param grammar the grammar being built
     * @throws IOException if the file exists but cannot be read
     */
    private static void readExceptions(Path file, char pos, Grammar grammar) throws IOException {
        if (!Files.exists(file)) return;
        for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
            String[] fields = line.trim().split("\\s+");
            for (int index = 1; index < fields.length; index++) grammar.addException(pos, fields[0].replace('_', ' '), fields[index].replace('_', ' '));
        }
    }

    //=======================================
    /**
     * Make a SUMO symbol from a WordNet word: "Albert_Einstein" gives AlbertEinstein;
     * characters not allowed in SUMO symbols are dropped, and a symbol not starting with a
     * letter gets a W in front.
     *
     * @param word the WordNet word
     * @return the symbol (possibly empty)
     */
    static String camel(String word) {
        StringBuilder sb = new StringBuilder();
        for (String part : word.split("[_\\s]+")) {
            String clean = part.replaceAll("[^A-Za-z0-9-]", "");
            if (clean.isEmpty()) continue;
            sb.append(Character.toUpperCase(clean.charAt(0))).append(clean.substring(1));
        }
        if (sb.length() > 0 && !Character.isLetter(sb.charAt(0))) sb.insert(0, 'W');
        return sb.toString();
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    public static void showHelp() {

        System.out.println("WordNet class: load the WordNet to SUMO mappings into a grammar");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  l <WordNetMappingsDir> - load the mappings into an empty grammar and print the counts");
        System.out.println("  c <word> - print the SUMO symbol made from a WordNet word (Albert_Einstein -> AlbertEinstein)");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its argument; no arguments or -h prints the help
     * @throws IOException if a file cannot be read
     */
    public static void main(String[] args) throws IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-l" -> System.out.println(load(Path.of(args[1]), new Grammar()));
            case "-c" -> System.out.println(camel(args[1]));
            default -> showHelp();
        }
    }
}
