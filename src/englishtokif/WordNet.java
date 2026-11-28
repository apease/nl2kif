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
 * Loads the WordNet 3.0 to SUMO mappings (WordNetMappings30-{noun,verb,adj,adv}.txt
 * in the SUMO repository's WordNetMappings directory) into a grammar.
 *
 * Each mapping line is a WordNet data-file record (synset offset, words,
 * pointers, gloss) with a SUMO term appended: &%Term followed by a mark.
 *   =  the synset is equivalent to the term
 *   +  the synset is subsumed by the term (the term is more general)
 *   @  the synset is an instance of the term (an individual: "Paris" @ City)
 *   :  [  ]  the same three, for the complement of the term
 *
 * Verb synsets also list WordNet's sentence frames ("Somebody ----s somebody
 * something" is frame 14); each verb sense keeps the frames that apply to
 * that word, and the parser uses them to prefer senses that fit the
 * clause's structure.
 *
 * Word sense guesses come from index.sense (same directory): for each word
 * and part of speech, every sense's SemCor tag count. A word's prior for a
 * SUMO term is the share of its sense weight on synsets mapped to that term,
 * with weight(sense) = tag count + 0.5 / sense number, so untagged senses
 * still count, earlier (more frequent) ones more. The parser adds at most
 * 0.5 x prior to a reading, less than one argument type fit (1), so SUMO's
 * domain/range constraints override these guesses whenever they apply.
 *
 * Nouns: = and + senses become phrases for the term in the main lexicon; @
 * senses become a new individual (the synset's first word, CamelCased) that
 * is an instance of the term. If SUMO already has that symbol and it is an
 * instance of the term (Einstein, a Man), the phrase is added to it; if it is
 * something else (Paris, Texas vs. SUMO's Paris), the sense is not used.
 * Noun complement mappings (28) are not used.
 * Verbs, adjectives and adverbs go into separate lexicons, used by the
 * parser's event clauses and attribute readings.
 * noun.exc and verb.exc supply irregular forms ("men" -> man, "went" -> go).
 * Words in stopwords.txt (and the parser's own grammar words) get no noun,
 * adjective or adverb senses: WordNet would otherwise read "a" as angstrom
 * and "I" as iodine. Verbs keep theirs.
 * FirstNames.csv: first names. The parser reads a capitalized first name
 * (and any capitalized words after it) as a person: (instance ?J Human)
 * (names "John" ?J).
 */
public class WordNet {

    public record Stats(int nounPhrases, int individuals, int verbs, int adjectives, int adverbs,
                        int skippedComplementNouns, int unmappedSenses, int stopwords, int firstNames) {}

    private record Synset(String term, char mark, String firstWord, List<String> words, List<int[]> frames) {
        /** Frames that apply to this word: frame bit mask. */
        long framesFor(String lemma) {
            int idx = words.indexOf(lemma.toLowerCase()) + 1;
            long mask = 0;
            for (int[] f : frames) if (f[1] == 0 || f[1] == idx) mask |= 1L << f[0];
            return mask;
        }
    }

    private static final Pattern MAPPING = Pattern.compile("&%([A-Za-z0-9_-]+)([=+@:\\[\\]])\\s*$");

    public static Stats load(Path dir, Grammar g) throws IOException {
        Map<String, Synset> synsets = new HashMap<>();     // "offset:pos" -> mapping
        for (String[] f : new String[][]{{"noun", "n"}, {"verb", "v"}, {"adj", "a"}, {"adv", "r"}})
            readMappings(dir.resolve("WordNetMappings30-" + f[0] + ".txt"), f[1].charAt(0), synsets);

        // lemma + pos -> term -> summed weight, and total weight
        Map<String, Map<String, double[]>> weights = new LinkedHashMap<>();
        Map<String, Double> totals = new HashMap<>();
        Map<String, Synset> anyIndividual = new HashMap<>();
        Map<String, long[]> frames = new HashMap<>();               // key \t termKey -> frame mask
        int unmapped = 0;
        try (BufferedReader r = Files.newBufferedReader(dir.resolve("index.sense"), StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split(" ");
                if (f.length < 4) continue;
                int pct = f[0].indexOf('%');
                String lemma = f[0].substring(0, pct);
                char pos = switch (f[0].charAt(pct + 1)) {
                    case '1' -> 'n'; case '2' -> 'v'; case '3', '5' -> 'a'; case '4' -> 'r'; default -> '?';
                };
                if (pos == '?') continue;
                double w = Integer.parseInt(f[3]) + 0.5 / Integer.parseInt(f[2]);
                String key = pos + ":" + lemma;
                totals.merge(key, w, Double::sum);
                Synset s = synsets.get(f[1] + ":" + pos);
                if (s == null) { unmapped++; continue; }
                String termKey = s.term + "\t" + s.mark;
                weights.computeIfAbsent(key, k -> new LinkedHashMap<>())
                       .computeIfAbsent(termKey, k -> new double[1])[0] += w;
                if (pos == 'v') frames.computeIfAbsent(key + "\t" + termKey, k -> new long[1])[0] |= s.framesFor(lemma);
                if (s.mark == '@') anyIndividual.put(key + "\t" + termKey, s);
            }
        }

        java.util.Set<String> stop = new java.util.HashSet<>(Grammar.STOPWORDS);
        Path stopFile = dir.resolve("stopwords.txt");
        if (Files.exists(stopFile))
            for (String w : Files.readAllLines(stopFile, StandardCharsets.ISO_8859_1))
                if (!w.isBlank()) stop.add(w.trim().toLowerCase());
        int nouns = 0, individuals = 0, complementNouns = 0;
        java.util.Set<String> verbs = new java.util.HashSet<>(), adjs = new java.util.HashSet<>(),
                              advs = new java.util.HashSet<>();
        for (Map.Entry<String, Map<String, double[]>> e : weights.entrySet()) {
            char pos = e.getKey().charAt(0);
            String lemma = e.getKey().substring(2);
            String phrase = Tokenizer.key(Tokenizer.tokenizeLower(lemma.replace('_', ' ')));
            double total = totals.get(e.getKey());
            if (pos != 'v' && stop.contains(phrase)) continue;
            for (Map.Entry<String, double[]> t : e.getValue().entrySet()) {
                String[] tm = t.getKey().split("\t");
                String term = tm[0];
                char mark = tm[1].charAt(0);
                double prior = t.getValue()[0] / total;
                if (pos == 'n') {
                    if (mark == '=' || mark == '+') { g.addTerm(term, phrase, prior); nouns++; }
                    else if (mark == '@') {
                        Synset s = anyIndividual.get(e.getKey() + "\t" + t.getKey());
                        String name = camel(s.firstWord);
                        if (name.isEmpty()) continue;
                        if (g.taxonomy.isKnown(name)) {
                            // an existing SUMO individual of the right kind: give it this phrase too
                            if (g.taxonomy.isInstance(name, term)) g.addTerm(name, phrase, prior);
                            continue;                           // otherwise a different thing by that name
                        }
                        g.taxonomy.addInstance(name, term);
                        g.addTerm(name, phrase, prior);
                        individuals++;
                    } else complementNouns++;
                } else {
                    long[] fr = frames.get(e.getKey() + "\t" + t.getKey());
                    g.addWordNetSense(pos, phrase, new Grammar.WnSense(term, mark, prior, fr == null ? 0 : fr[0]));
                    (pos == 'v' ? verbs : pos == 'a' ? adjs : advs).add(phrase);
                }
            }
        }
        readExceptions(dir.resolve("noun.exc"), 'n', g);
        readExceptions(dir.resolve("verb.exc"), 'v', g);
        int names = 0;
        Path namesFile = dir.resolve("FirstNames.csv");
        if (Files.exists(namesFile))
            for (String line : Files.readAllLines(namesFile, StandardCharsets.ISO_8859_1)) {
                String[] cols = line.split(",");
                String name = cols[0].replace("\"", "").trim();
                if (name.isEmpty() || name.equals("name")) continue;
                g.addFirstName(name, cols.length > 1 ? cols[1].replace("\"", "").trim() : null);
                names++;
            }
        return new Stats(nouns, individuals, verbs.size(), adjs.size(), advs.size(), complementNouns, unmapped,
                         stop.size(), names);
    }

    private static void readMappings(Path file, char pos, Map<String, Synset> out) throws IOException {
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || !Character.isDigit(line.charAt(0))) continue;
                Matcher m = MAPPING.matcher(line);
                if (!m.find()) continue;
                // offset lex_filenum ss_type w_cnt (word lex_id)* p_cnt (ptr offset pos src/tgt)* [f_cnt (+ f w)*] | gloss
                String[] f = line.substring(0, line.indexOf(" | ") > 0 ? line.indexOf(" | ") : line.length()).split(" ");
                int wcnt = Integer.parseInt(f[3], 16);
                List<String> words = new ArrayList<>();
                for (int k = 0; k < wcnt; k++) words.add(f[4 + 2 * k].replaceAll("\\(.*\\)$", "").toLowerCase());
                String firstWord = f[4].replaceAll("\\(.*\\)$", "");     // adjective markers: big(a)
                int at = 4 + 2 * wcnt;
                int pcnt = Integer.parseInt(f[at]);
                at += 1 + 4 * pcnt;
                List<int[]> frames = new ArrayList<>();
                if (pos == 'v' && at < f.length) {
                    int fcnt = Integer.parseInt(f[at]);
                    for (int k = 0; k < fcnt; k++)
                        frames.add(new int[]{Integer.parseInt(f[at + 2 + 3 * k]), Integer.parseInt(f[at + 3 + 3 * k], 16)});
                }
                out.put(f[0] + ":" + pos, new Synset(m.group(1), m.group(2).charAt(0), firstWord, words, frames));
            }
        }
    }

    private static void readExceptions(Path file, char pos, Grammar g) throws IOException {
        if (!Files.exists(file)) return;
        for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
            String[] f = line.trim().split("\\s+");
            for (int i = 1; i < f.length; i++) g.addException(pos, f[0].replace('_', ' '), f[i].replace('_', ' '));
        }
    }

    /** "Albert_Einstein" -> AlbertEinstein; drops characters not allowed in SUMO symbols. */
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
}
