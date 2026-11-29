package englishtokif;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The discourse of a chat, in the manner of Discourse Representation Theory: each asserted
 * statement is a discourse representation structure (DRS), a box of discourse referents
 * and the conditions on them. The referents that a later sentence can refer back to are
 * the accessible ones: entities introduced at the top of a box (not events, and not ones
 * inside a negation, an implication, a universal quantifier or a disjunction, which make
 * them inaccessible).
 *
 * A pronoun (he, him, she, her, it, they, them; the possessives his, her, its, their) in a
 * new sentence is resolved against them:
 * <ol>
 *   <li>agreement: sex (a first name's, Man or Woman, a Male or Female attribute; "it" only
 *       for what is not a person), and number (a plural noun, a group);</li>
 *   <li>SUMO's types and the argument types of relations: each candidate is put in the
 *       pronoun's place ("He bought bread." becomes "John bought bread.", "It barked."
 *       becomes "The dog barked.") and the sentence is parsed again, so that the grammar's
 *       types, the ProcessTypes rows and the relations' argument types decide which
 *       candidates make sense; a possessive is checked against the argument types of the
 *       relations its variable fills;</li>
 *   <li>tense and salience: a referent of the sentence just before, of a sentence in the
 *       same tense, and a subject (agent) rank higher.</li>
 * </ol>
 * "The professor" can also refer to a named referent described so before ("John is a
 * professor."), and "the table" to the table introduced before. The translation of the
 * rewritten sentence carries the referent's identifying conditions: (instance ?JOHN Human)
 * (names "John" ?JOHN).
 *
 * Major methods: {@link #add} (a statement's box), {@link #resolve} (a sentence's
 * pronouns), {@link #applyPossessives} and {@link #keeping}. Uses a {@link Parser} to try
 * the candidates; used by {@link Chat} and {@link TestStatus}. The boxes are kept in the
 * object, in order.
 */
final class Discourse {

    /**
     * A discourse referent, an entity a statement introduced: its label (x1, x2 ...), its
     * variable or constant in the statement, its most specific class, its name, the noun that
     * introduced it, its sex ('M', 'F', '?' for a person or animal of unknown sex, 'N' for a
     * thing), whether it is plural, whether it was the agent, the conditions about it alone,
     * the sentence that introduced it and the sentence that last mentioned it.
     */
    static final class Referent {
        final String label;          // x1, x2, ...
        final String var;            // its variable (or constant) in the statement's SUO-KIF
        final String cls;            // its most specific class
        final String name;           // the name it was given, or null
        final String head;           // the noun it was introduced by ("store"), or null
        String pluralHead;           // for a plural: the noun as it was ("dogs")
        String constantName;         // a SUMO constant's English ("Scotland"), said without "the"
        final char gender;           // 'M', 'F', '?' (a person or animal of unknown sex), 'N' (a thing)
        final boolean plural;
        final boolean subject;       // the agent of the statement's event
        final List<String> conditions;   // the atoms about it alone (instance, names, attribute)
        final int sentence;
        int lastMention;             // the sentence that last referred to it

        //=======================================
        /**
         * Make a referent.
         *
         * @param label its label
         * @param var its variable or constant
         * @param cls its most specific class
         * @param name its name, or null
         * @param head the noun that introduced it, or null
         * @param gender its sex: 'M', 'F', '?' or 'N'
         * @param plural whether it is plural
         * @param subject whether it was the agent of the statement's event
         * @param conditions the atomic formulas about it alone (instance, names, attribute)
         * @param sentence the number of the sentence that introduced it
         */
        Referent(String label, String var, String cls, String name, String head, char gender, boolean plural,
                 boolean subject, List<String> conditions, int sentence) {
            this.label = label; this.var = var; this.cls = cls; this.name = name; this.head = head;
            this.gender = gender; this.plural = plural; this.subject = subject; this.conditions = conditions;
            this.sentence = sentence;
            this.lastMention = sentence;
        }

        //=======================================
        /**
         * How the referent can be said: its name, a constant's English, or "the" and its noun.
         *
         * @return the phrase
         */
        String phrase() {
            if (name != null) return name;
            if (constantName != null) return constantName;
            if (plural && pluralHead != null) return "the " + pluralHead;
            return "the " + (head != null ? head : words(cls));
        }

        //=======================================
        /**
         * Describe the referent, for messages.
         *
         * @return its label, phrase, class, sex, number and whether it was the subject
         */
        String describe() {
            String gloss = switch (gender) { case 'M' -> "male"; case 'F' -> "female"; case 'N' -> "a thing"; default -> "sex unknown"; };
            return label + " = " + phrase() + "  ("
                   + cls + ", " + gloss + ", " + (plural ? "plural" : "singular") + (subject ? ", subject" : "") + ")";
        }
    }

    /**
     * One statement's DRS: the sentence's number, its English, its tense, its referents and
     * its accessible conditions.
     */
    record Box(int sentence, String english, String tense, List<Referent> referents, List<String> conditions) {
        //=======================================
        /**
         * Write the box readably.
         *
         * @return the box, over several lines
         */
        String show() {
            StringBuilder sb = new StringBuilder();
            List<String> labels = new ArrayList<>();
            for (Referent referent : referents) labels.add(referent.label);
            sb.append("DRS of sentence ").append(sentence).append(" \"").append(english).append("\":\n");
            sb.append("      [ ").append(String.join(", ", labels)).append(" |\n");
            for (String condition : conditions) sb.append("        ").append(condition).append('\n');
            sb.append("      ]");
            return sb.toString();
        }
    }

    /**
     * A pronoun resolved: the pronoun, the referent, the box it came from, the other
     * candidates, and whether it is a possessive.
     */
    record Resolution(String pronoun, Referent referent, Box box, List<Referent> rivals, boolean possessive) {
        //=======================================
        /**
         * The pronoun's variable in a translation.
         *
         * @return ?HE, ?SHE, ?IT or ?THEY
         */
        String variable() {
            return "?" + switch (PRONOUN_KIND.get(pronoun.toLowerCase())) { case "he" -> "HE"; case "she" -> "SHE"; case "it" -> "IT"; default -> "THEY"; };
        }
    }

    /**
     * A rewritten sentence and how its pronouns were resolved.
     */
    record Rewrite(String sentence, List<Resolution> resolutions) {}

    private final List<Box> boxes = new ArrayList<>();
    private int nextLabel = 1;
    private final Grammar grammar;
    private final Taxonomy tax;

    //=======================================
    /**
     * Make an empty discourse.
     *
     * @param grammar the grammar, whose lexicon and taxonomy are used
     */
    Discourse(Grammar grammar) {
        this.grammar = grammar;
        this.tax = grammar.taxonomy;
    }

    //=======================================
    /**
     * The boxes so far.
     *
     * @return the boxes, in order (not modifiable)
     */
    List<Box> boxes() { return Collections.unmodifiableList(boxes); }

    //=======================================
    /**
     * Forget the discourse. Side effect: removes every box.
     */
    void clear() { boxes.clear(); nextLabel = 1; }

    // ------------------------------------------------------------------ pronouns

    private static final Map<String, String> PRONOUN_KIND = Map.ofEntries(
        Map.entry("he", "he"), Map.entry("him", "he"), Map.entry("himself", "he"), Map.entry("his", "he"),
        Map.entry("she", "she"), Map.entry("her", "she"), Map.entry("herself", "she"), Map.entry("hers", "she"),
        Map.entry("it", "it"), Map.entry("itself", "it"), Map.entry("its", "it"),
        Map.entry("they", "they"), Map.entry("them", "they"), Map.entry("themselves", "they"), Map.entry("their", "they"));
    private static final Set<String> POSSESSIVES = Set.of("his", "its", "their");

    //=======================================
    /**
     * Find the pronouns of a sentence.
     *
     * @param words the sentence's words
     * @return the word position of each pronoun, as one-element arrays
     */
    static List<int[]> pronouns(String[] words) {
        List<int[]> out = new ArrayList<>();
        for (int index = 0; index < words.length; index++) if (PRONOUN_KIND.containsKey(words[index].toLowerCase())) out.add(new int[]{index});
        return out;
    }

    //=======================================
    /**
     * Decide whether a referent agrees with a pronoun in sex and number.
     *
     * @param referent the referent
     * @param kind the pronoun's kind: he, she, it or they
     * @return true if it agrees
     */
    private boolean agrees(Referent referent, String kind) {
        boolean person = tax.isSubclass(referent.cls, "Human") || referent.cls.equals("Human");
        boolean animal = tax.isSubclass(referent.cls, "Animal");
        return switch (kind) {
            case "he" -> !referent.plural && (referent.gender == 'M' || (referent.gender == '?' && (person || animal)));
            case "she" -> !referent.plural && (referent.gender == 'F' || (referent.gender == '?' && (person || animal)));
            case "it" -> !referent.plural && !person;
            case "they" -> referent.plural;
            default -> false;
        };
    }

    //=======================================
    /**
     * Resolve the pronouns of a sentence: for each, the candidates that agree are put in its
     * place and the sentence parsed; the candidate whose reading scores best (with the bonuses
     * for recency, tense and salience) is chosen. Possessives ("his car") are left in the
     * sentence and replaced in the translation by {@link #applyPossessives}: for them only
     * agreement, recency and salience count.
     *
     * @param sentence the sentence
     * @param parser the parser that reads each candidate's rewrite
     * @param tense the sentence's tense
     * @return the rewrite, or null if the sentence has no pronoun that a referent agrees with
     */
    Rewrite resolve(String sentence, Parser parser, String tense) {
        return resolve(sentence, parser, tense, (trial, referent) -> {
            for (Parser.Result result : parser.parse(trial))
                if (Simplifier.invented(result).isEmpty() && keeps(result.kif, referent)) return result.score;
            return Double.NaN;
        });
    }

    //=======================================
    /**
     * Find the tense of a sentence from its first word that shows one.
     *
     * @param sentence the sentence
     * @param parser the parser, which knows the verb forms
     * @return "past", "future" or "present"
     */
    static String tenseOf(String sentence, Parser parser) {
        for (String word : sentence.split("[\\s.,;:!?]+")) {
            if (word.isEmpty()) continue;
            String text = parser.tenseOfWord(word);
            if (text != null) return text;
        }
        return "present";
    }

    //=======================================
    /**
     * Resolve the pronouns and the definite descriptions of a sentence, scoring each
     * candidate's rewrite with a scorer.
     *
     * @param sentence the sentence
     * @param parser the parser
     * @param tense the sentence's tense
     * @param scorer gives the score of a rewrite with a candidate in a pronoun's place (NaN:
     *        no reading, so the candidate does not fit)
     * @return the rewrite, or null if nothing was resolved
     */
    Rewrite resolve(String sentence, Parser parser, String tense,
                    java.util.function.BiFunction<String, Referent, Double> scorer) {
        if (boxes.isEmpty()) return null;
        Resolving state = new Resolving(sentence.strip().split("\\s+"));
        for (int index = 0; index < state.words.length; index++) {
            String word = state.words[index].replaceAll("[.,;:!?]+$", "");
            String punct = state.words[index].substring(word.length());
            // "the professor": a named referent described so before ("John is a professor.")
            if (word.equalsIgnoreCase("the") && punct.isEmpty() && index + 1 < state.words.length
                    && resolveDefinite(state, index, parser)) {
                index++;
                continue;
            }
            resolvePronoun(state, index, word, punct, sentence, parser, tense, scorer);
        }
        if (!state.changed) return null;
        StringBuilder out = new StringBuilder();
        for (String word : state.words) if (!word.isEmpty()) out.append(out.length() == 0 ? "" : " ").append(word);
        return new Rewrite(out.toString(), state.done);
    }

    /**
     * A sentence being resolved: its words (rewritten in place), the resolutions so far, and
     * whether anything has changed.
     */
    private static final class Resolving {
        final String[] words;
        final List<Resolution> done = new ArrayList<>();
        boolean changed = false;

        //=======================================
        /**
         * Start resolving a sentence.
         *
         * @param words its words
         */
        Resolving(String[] words) { this.words = words; }
    }

    //=======================================
    /**
     * Resolve "the NOUN" at a position: a named referent that the noun describes ("the
     * professor" for John, after "John is a professor."), which replaces the phrase, or the
     * same unnamed referent introduced by that noun before ("the table"), which is recorded.
     * Side effect: changes the words and adds a resolution.
     *
     * @param state the sentence being resolved
     * @param index the position of "the"
     * @param parser the parser
     * @return true if the phrase was resolved
     */
    private boolean resolveDefinite(Resolving state, int index, Parser parser) {
        String[] words = state.words;
        String next = words[index + 1], noun = next.replaceAll("[.,;:!?]+$", ""), tail = next.substring(noun.length()), poss = "";
        if (noun.endsWith("'s")) { poss = "'s"; noun = noun.substring(0, noun.length() - 2); }
        String after = index + 2 < words.length ? words[index + 2].replaceAll("[.,;:!?]+$", "") : "";
        boolean nounEnds = index + 2 >= words.length || !tail.isEmpty() || !poss.isEmpty()
                           || parser.isVerbForm(after) || !isNounAhead(after, parser);
        Referent described = nounEnds ? describedBy(noun.toLowerCase(), parser) : null;
        if (described == null && nounEnds) {               // "the table" again: the same referent, said the same way
            Referent same = sameHead(noun.toLowerCase(), parser);
            if (same != null) {
                state.changed = true;
                state.done.add(new Resolution("the " + noun, same, boxOf(same), List.of(), false));
                return true;
            }
        }
        if (described == null) return false;
        words[index] = (index == 0 ? capitalize(described.phrase()) : described.phrase()) + poss + tail;
        words[index + 1] = "";
        state.changed = true;
        state.done.add(new Resolution("the " + noun, described, boxOf(described), List.of(), false));
        return true;
    }

    //=======================================
    /**
     * Resolve the pronoun at a position, if the word is one: list the candidates that agree,
     * choose the best, and put it in the pronoun's place (a possessive stays). "It" in "It is
     * cold" is the weather and is left alone. Side effect: changes the words and adds a
     * resolution.
     *
     * @param state the sentence being resolved
     * @param index the position
     * @param word the word, without punctuation
     * @param punct the punctuation after it
     * @param sentence the whole sentence
     * @param parser the parser
     * @param tense the sentence's tense
     * @param scorer gives the score of a rewrite with a candidate in the pronoun's place
     */
    private void resolvePronoun(Resolving state, int index, String word, String punct, String sentence, Parser parser,
                                String tense, java.util.function.BiFunction<String, Referent, Double> scorer) {
        String[] words = state.words;
        String kind = PRONOUN_KIND.get(word.toLowerCase());
        if (kind == null) return;
        if (word.equalsIgnoreCase("it") && index + 1 < words.length && words[index + 1].matches("(?i)is|was|'s") && index == 0
            && sentence.toLowerCase().matches("^it(?:'s| is| was) (?:cold|hot|warm|raining|snowing|sunny|windy|cloudy|dark|late|early)\\b.*"))
            return;                                       // "It is cold": the weather, not a referent
        List<Referent> candidates = new ArrayList<>();
        for (int box = boxes.size() - 1; box >= 0; box--)
            for (Referent referent : boxes.get(box).referents())
                if (agrees(referent, kind) && !candidates.contains(referent)) candidates.add(referent);
        if (candidates.isEmpty()) return;
        boolean possessive = POSSESSIVES.contains(word.toLowerCase()) || (word.equalsIgnoreCase("her") && index + 1 < words.length
                              && !words[index + 1].matches("(?i)[.,;:!?]?") && isNounAhead(words[index + 1], parser));
        boolean reflexive = word.toLowerCase().endsWith("self") || word.toLowerCase().endsWith("selves");
        List<Referent> rivals = new ArrayList<>();
        Referent best = choose(state, index, punct, candidates, kind, possessive, reflexive, tense, scorer, rivals);
        if (best == null) return;
        if (!possessive) {                 // a possessive stays: its variable is replaced in the translation
            String replacement = best.phrase();
            if (index == 0) replacement = best.name == null && best.constantName == null ? "The " + best.phrase().substring(4) : capitalize(replacement);
            words[index] = replacement + punct;
        }
        state.changed = true;
        state.done.add(new Resolution(word, best, boxOf(best), rivals, possessive));
    }

    //=======================================
    /**
     * Choose the best candidate for a pronoun. Two pronouns of one sentence are different
     * things ("She fed it."), unless one is reflexive. Side effect: adds the candidates not
     * chosen to the rivals.
     *
     * @param state the sentence being resolved
     * @param index the pronoun's position
     * @param punct the punctuation after it
     * @param candidates the referents that agree, most recent first
     * @param kind the pronoun's kind
     * @param possessive whether it is a possessive (scored without parsing)
     * @param reflexive whether it is reflexive
     * @param tense the sentence's tense
     * @param scorer gives the score of a rewrite with a candidate in the pronoun's place
     * @param rivals the other candidates, in the order found
     * @return the best candidate, or null if none fits
     */
    private Referent choose(Resolving state, int index, String punct, List<Referent> candidates, String kind, boolean possessive,
                            boolean reflexive, String tense, java.util.function.BiFunction<String, Referent, Double> scorer,
                            List<Referent> rivals) {
        Referent best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Referent referent : candidates) {
            // two pronouns of one sentence are different things ("She fed it."), unless one is reflexive
            boolean taken = false;
            for (Resolution resolution : state.done) taken |= resolution.referent() == referent;
            if (taken && !reflexive) continue;
            double bonus = salience(referent, tense) + agreementBonus(referent, kind);
            double score;
            if (possessive) score = bonus;
            else {
                String[] trial = state.words.clone();
                trial[index] = (index == 0 ? capitalize(referent.phrase()) : referent.phrase()) + punct;
                if (index == 0 && referent.name == null && referent.constantName == null) trial[index] = "The " + referent.phrase().substring(4) + punct;
                double fit = scorer.apply(String.join(" ", trial), referent);
                if (Double.isNaN(fit)) continue;                  // SUMO's types rule it out
                score = fit + bonus;
            }
            if (best == null || score > bestScore + 1e-9) { if (best != null) rivals.add(best); best = referent; bestScore = score; }
            else rivals.add(referent);
        }
        return best;
    }

    //=======================================
    /**
     * Find the most recent unnamed singular referent introduced by a noun ("the table" after
     * "a table").
     *
     * @param noun the noun, in lower case
     * @param parser the parser
     * @return the referent, or null
     */
    private Referent sameHead(String noun, Parser parser) {
        Set<String> forms = new HashSet<>(List.of(noun));
        for (int box = boxes.size() - 1; box >= 0; box--)
            for (Referent referent : boxes.get(box).referents())
                if (referent.name == null && referent.constantName == null && !referent.plural && referent.head != null && forms.contains(referent.head.toLowerCase()))
                    return referent;
        return null;
    }

    //=======================================
    /**
     * Find the most recent named referent (or SUMO constant) that a noun describes: one with
     * (attribute ?X T) or (instance ?X T) for a SUMO term T of the noun, other than its own
     * most general class. "the professor" after "John is a professor." is John.
     *
     * @param noun the noun, in lower case
     * @param parser the parser, for the noun's singular forms and senses
     * @return the referent, or null
     */
    private Referent describedBy(String noun, Parser parser) {
        Set<String> terms = new HashSet<>();
        List<String> forms = new ArrayList<>(List.of(noun));
        forms.addAll(parser.singularsOf(noun));
        for (String form : forms) {
            for (Grammar.WnSense sense : parser.grammar().wordNetSenses('n', form)) terms.add(sense.term());
            terms.addAll(parser.grammar().lookupTerm(form));
        }
        terms.removeAll(Set.of("Human", "Object", "Entity", "Physical", "Agent", "CognitiveAgent", "Animal", "Organism"));
        if (terms.isEmpty()) return null;
        for (int box = boxes.size() - 1; box >= 0; box--)
            for (Referent referent : boxes.get(box).referents()) {
                if (referent.name == null && referent.constantName == null) continue;
                for (String cond : referent.conditions)
                    for (String term : terms)
                        if (cond.equals("(attribute " + referent.var + " " + term + ")")
                            || (cond.equals("(instance " + referent.var + " " + term + ")") && !term.equals(referent.cls)))
                            return referent;
            }
        return null;
    }


    //=======================================
    /**
     * Replace each possessive's variable in a translation (?HE in (possesses ?HE ?C)) by its
     * referent: a fresh variable with the referent's conditions ((instance ?JOHN Human)
     * (names "John" ?JOHN)), or the constant itself.
     *
     * @param kif the translation
     * @param resolutions the sentence's resolutions
     * @return the new translation, or null if a relation's argument type rules a referent out
     */
    String applyPossessives(String kif, List<Resolution> resolutions) {
        String out = kif;
        for (Resolution resolution : resolutions) {
            if (!resolution.possessive()) continue;
            String value = resolution.variable();
            if (!Pattern.compile(Pattern.quote(value) + "(?![\\w-])").matcher(out).find()) continue;
            Referent referent = resolution.referent();
            if (!fitsArguments(out, value, referent.cls)) return null;
            String target = referent.var.startsWith("?") ? fresh(out, referent.var) : referent.var;
            out = out.replaceAll(Pattern.quote(value) + "(?![\\w-])", Matcher.quoteReplacement(target));
            String own = String.join(" ", referent.conditions).replaceAll(Pattern.quote(referent.var) + "(?![\\w-])", Matcher.quoteReplacement(target));
            String instanceAtom = "\\(instance " + Pattern.quote(target) + " [A-Za-z]+\\)";
            if (referent.var.startsWith("?")) out = out.replaceFirst(instanceAtom, Matcher.quoteReplacement(own));
            else {                                   // a constant: no variable to quantify
                out = out.replaceFirst("\\s*" + instanceAtom, "");
                out = out.replaceAll("\\(exists \\(([^()]*?)\\b" + Pattern.quote(target) + "\\b\\s*", "(exists ($1");
            }
        }
        return out;
    }

    //=======================================
    /**
     * Decide whether the relations a variable fills admit a class.
     *
     * @param kif the translation
     * @param var the variable
     * @param cls the class
     * @return false if some argument type is known and excludes the class
     */
    private boolean fitsArguments(String kif, String var, String cls) {
        Object term;
        try { term = KifCompare.parse(kif); } catch (RuntimeException error) { return true; }
        List<List<?>> atoms = new ArrayList<>();
        collect(term, atoms);
        for (List<?> args : atoms) {
            if (args.isEmpty() || !(args.get(0) instanceof String rel) || rel.equals("instance")) continue;
            for (int pos = 1; pos < args.size(); pos++) {
                if (!var.equals(args.get(pos))) continue;
                String domain = tax.domain(rel, pos);
                if (domain != null && tax.isKnown(domain) && !domain.equals(cls) && !tax.isSubclass(cls, domain)
                    && !(tax.isClass(domain) && tax.isSubclass(domain, cls))) return false;
            }
        }
        return true;
    }

    //=======================================
    /**
     * List the atomic formulas of a tree, looking inside the logical operators and
     * quantifiers, and the formulas nested in arguments. Side effect: adds to the list.
     *
     * @param term the tree
     * @param out the atomic formulas
     */
    private static void collect(Object term, List<List<?>> out) {
        if (!(term instanceof List<?> list) || list.isEmpty()) return;
        if (list.get(0) instanceof String op && Set.of("and", "or", "not", "=>", "<=>").contains(op)) {
            for (Object item : list.subList(1, list.size())) collect(item, out);
        } else if (list.get(0) instanceof String op && (op.equals("exists") || op.equals("forall")) && list.size() == 3) {
            collect(list.get(2), out);
        } else {
            out.add(list);
            for (Object item : list) collect(item, out);
        }
    }

    //=======================================
    /**
     * Make a variable that does not occur in a formula.
     *
     * @param kif the formula
     * @param base the variable wanted
     * @return the variable, or it with a number added
     */
    private static String fresh(String kif, String base) {
        String value = base;
        for (int count = 2; Pattern.compile(Pattern.quote(value) + "(?![\\w-])").matcher(kif).find(); count++) value = base + count;
        return value;
    }

    //=======================================
    /**
     * Decide whether a word is a noun and not a verb.
     *
     * @param word the word
     * @param parser the parser (not used)
     * @return true if it names a term and has no verb sense
     */
    private boolean isNounAhead(String word, Parser parser) {
        String item = word.toLowerCase().replaceAll("[.,;:!?]+$", "");
        return !grammar.lookupTerm(item).isEmpty() && grammar.wordNetSenses('v', item).isEmpty();
    }

    //=======================================
    /**
     * Judge how well a candidate agrees with he or she: a person of the pronoun's known sex
     * best; a person of unknown sex less; an animal of unknown sex only when no person fits
     * ("the dog ... he").
     *
     * @param referent the candidate
     * @param kind the pronoun's kind
     * @return the bonus (0 for it and they)
     */
    private double agreementBonus(Referent referent, String kind) {
        boolean person = tax.isSubclass(referent.cls, "Human") || referent.cls.equals("Human");
        if (kind.equals("he") || kind.equals("she")) {
            if (referent.gender == 'M' || referent.gender == 'F') return 2.0;
            return person ? 0.5 : -4.0;
        }
        return 0;
    }

    //=======================================
    /**
     * Decide whether a reading keeps a referent as what it was: its name, or an instance of
     * its class ("John ate the dog." must not read the dog as a hot dog).
     *
     * @param kif the reading
     * @param referent the referent
     * @return true if it does
     */
    static boolean keeps(String kif, Referent referent) {
        if (referent.name != null) return kif.contains("(names \"" + referent.name + "\" ");
        if (!referent.var.startsWith("?")) return kif.contains(referent.var);
        return Pattern.compile("\\(instance \\?[\\w-]+ " + Pattern.quote(referent.cls) + "\\)").matcher(kif).find();
    }

    //=======================================
    /**
     * Keep the readings that keep every resolved referent (all of them, if none does).
     *
     * @param results the readings
     * @param resolved the resolutions
     * @return the readings kept
     */
    static List<Parser.Result> keeping(List<Parser.Result> results, List<Resolution> resolved) {
        List<Parser.Result> out = new ArrayList<>();
        for (Parser.Result result : results) {
            boolean all = true;
            for (Resolution resolution : resolved) if (!resolution.possessive()) all &= keeps(result.kif, resolution.referent());
            if (all) out.add(result);
        }
        return out.isEmpty() ? results : out;
    }

    //=======================================
    /**
     * Score a candidate's recency, tense and salience: each sentence back costs a point; the
     * same tense and being the subject add a little.
     *
     * @param referent the candidate
     * @param tense the new sentence's tense
     * @return the score
     */
    private double salience(Referent referent, String tense) {
        int last = boxes.get(boxes.size() - 1).sentence();
        Box box = boxOf(referent);
        double value = -1.0 * (last - referent.lastMention);           // each sentence back costs a point
        if (box != null && tense != null && tense.equals(box.tense())) value += 0.3;
        if (referent.subject) value += 0.5;
        return value;
    }

    //=======================================
    /**
     * Find the latest box that has a referent: the one a reference to it uses.
     *
     * @param referent the referent
     * @return the box, or null
     */
    private Box boxOf(Referent referent) {
        for (int index = boxes.size() - 1; index >= 0; index--) if (boxes.get(index).referents().contains(referent)) return boxes.get(index);
        return null;
    }

    //=======================================
    /**
     * Capitalize the first letter of a text.
     *
     * @param text the text
     * @return the text with its first letter in upper case
     */
    private static String capitalize(String text) { return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1); }

    //=======================================
    /**
     * Write a CamelCase class name as words: "RetailStore" gives "retail store".
     *
     * @param cls the class
     * @return the words
     */
    static String words(String cls) {
        return cls.replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase();
    }

    // ------------------------------------------------------------------ building the DRS

    //=======================================
    /**
     * Add an asserted statement's box: its accessible entity referents (not events), each
     * with its class, name, sex and number. Side effect: adds the box.
     *
     * @param sentence the sentence's number
     * @param english the sentence
     * @param kif its translation
     * @param heads the noun that introduced each variable
     * @param tense its tense
     * @param parser the parser
     * @return the box, or null if the translation cannot be read
     */
    Box add(int sentence, String english, String kif, Map<String, String> heads, String tense, Parser parser) {
        return add(sentence, english, kif, heads, tense, parser, List.of());
    }

    //=======================================
    /**
     * Add an asserted statement's box, where some of its entities are referents already in
     * the discourse: those a pronoun was resolved to, and people of the same name. They are
     * mentioned again (and become the most recent), not added anew. Side effects: adds the
     * box, updates the referents mentioned again, and records them for {@link #mentioned}.
     *
     * @param sentence the sentence's number
     * @param english the sentence
     * @param kif its translation
     * @param heads the noun that introduced each variable
     * @param tense its tense
     * @param parser the parser
     * @param resolved the sentence's resolutions
     * @return the box, or null if the translation cannot be read
     */
    Box add(int sentence, String english, String kif, Map<String, String> heads, String tense, Parser parser,
            List<Resolution> resolved) {
        Object term;
        try { term = KifCompare.parse(kif); } catch (RuntimeException error) { return null; }
        List<Object> top = new ArrayList<>();
        Set<String> vars = new LinkedHashSet<>();
        accessible(term, top, vars);
        List<String> conditions = new ArrayList<>();
        for (Object atom : top) conditions.add(KifCompare.str(atom));
        // the things referred to: top-level variables, and constants given a class or a name
        Map<String, List<List<?>>> about = new LinkedHashMap<>();
        for (Object atom : top)
            if (atom instanceof List<?> list && list.size() >= 2)
                for (int pos = 1; pos < list.size(); pos++)
                    if (list.get(pos) instanceof String arg && (vars.contains(arg) || isEntityConstant(arg, list)))
                        about.computeIfAbsent(arg, unused -> new ArrayList<>()).add(list);
        List<Referent> refs = new ArrayList<>();
        mentioned = new ArrayList<>();
        for (Map.Entry<String, List<List<?>>> entry : about.entrySet()) {
            Referent referent = referentFor(entry.getKey(), entry.getValue(), sentence, english, heads, parser, resolved);
            if (referent != null) refs.add(referent);
        }
        Box box = new Box(sentence, english, tense, refs, conditions);
        boxes.add(box);
        return box;
    }

    /**
     * What the atomic formulas of a statement say about one entity: its most specific class,
     * its name, its sex, whether it is the agent, and the conditions about it alone.
     */
    private final class Facts {
        String cls = null, name = null;
        char gender = '?';
        boolean subject = false;
        final List<String> own = new ArrayList<>();

        //=======================================
        /**
         * Collect what the atomic formulas say about an entity; a SUMO constant with no class
         * stated gets one of its classes.
         *
         * @param item the entity's variable or constant
         * @param atoms the atomic formulas that mention it
         */
        Facts(String item, List<List<?>> atoms) {
            for (List<?> list : atoms) {
                String rel = String.valueOf(list.get(0));
                if (rel.equals("instance") && list.size() == 3 && item.equals(list.get(1)) && list.get(2) instanceof String type) {
                    if (cls == null || tax.isSubclass(type, cls)) cls = type;
                    own.add(KifCompare.str(list));
                } else if (rel.equals("names") && list.size() == 3 && item.equals(list.get(2)) && list.get(1) instanceof String label) {
                    name = label.replaceAll("^\"|\"$", "");
                    own.add(KifCompare.str(list));
                } else if (rel.equals("attribute") && list.size() == 3 && item.equals(list.get(1))) {
                    if ("Male".equals(list.get(2))) gender = 'M';
                    if ("Female".equals(list.get(2))) gender = 'F';
                    own.add(KifCompare.str(list));
                } else if (rel.equals("agent") && list.size() == 3 && item.equals(list.get(2))) subject = true;
            }
            if (cls == null && !item.startsWith("?")) {              // a SUMO constant: Scotland
                Set<String> classes = tax.classesOf(item);
                if (!classes.isEmpty()) cls = classes.iterator().next();
            }
        }
    }

    //=======================================
    /**
     * Make the referent of one entity of a statement, or mention again the referent it
     * already is. Events and things with no class are not referents. Side effects: may add
     * conditions to an earlier referent and record it as mentioned.
     *
     * @param item the entity's variable or constant
     * @param atoms the atomic formulas that mention it
     * @param sentence the sentence's number
     * @param english the sentence
     * @param heads the noun that introduced each variable
     * @param parser the parser
     * @param resolved the sentence's resolutions
     * @return the referent, or null if the entity is not one
     */
    private Referent referentFor(String item, List<List<?>> atoms, int sentence, String english, Map<String, String> heads,
                                 Parser parser, List<Resolution> resolved) {
        Facts facts = new Facts(item, atoms);
        String cls = facts.cls;
        if (cls == null || isEvent(cls)) return null;            // events are not referred to by pronouns
        char gender = facts.gender == '?' ? genderOf(cls, facts.name) : facts.gender;
        boolean plural = tax.isSubclass(cls, "Group") || tax.isSubclass(cls, "Collection")
                         || pluralHead(heads.get(item), parser);
        String head = heads.get(item);
        if (head == null) head = headIn(english, cls, parser);    // "bread", for BreadOrBiscuit
        String asWritten = head;
        if (head != null && plural) head = singular(head, parser);
        Referent known = earlier(facts.name, cls, head, resolved);
        if (known != null) {
            known.lastMention = sentence;
            for (String cond : facts.own) {                 // what this sentence adds: "John is a professor."
                String renamed = known.var.equals(item) ? cond
                    : cond.replaceAll(Pattern.quote(item) + "(?![\\w-])", Matcher.quoteReplacement(known.var));
                if (!known.conditions.contains(renamed)) known.conditions.add(renamed);
            }
            mentioned.add(known);
            return known;
        }
        Referent referent = new Referent("x" + nextLabel++, item, cls, facts.name, head, gender, plural, facts.subject,
                                         facts.own, sentence);
        if (plural) referent.pluralHead = asWritten;
        if (!item.startsWith("?") && facts.name == null) {             // a SUMO constant: its English, as written
            String word = headIn(english, item, parser);
            referent.constantName = word != null ? Arrays.stream(word.split(" ")).map(Discourse::capitalize)
                                                  .reduce((left, right) -> left + " " + right).orElse(item) : item;
        }
        return referent;
    }

    /** The referents the last add() found already in the discourse. */
    private List<Referent> mentioned = new ArrayList<>();

    //=======================================
    /**
     * The referents that the last {@link #add} found already in the discourse.
     *
     * @return the referents
     */
    List<Referent> mentioned() { return mentioned; }

    //=======================================
    /**
     * Find a referent already in the discourse that an entity is: one a pronoun was resolved
     * to, or a person of the same name.
     *
     * @param name the entity's name, or null
     * @param cls its class
     * @param head the noun that introduced it, or null
     * @param resolved the sentence's resolutions
     * @return the referent, or null
     */
    private Referent earlier(String name, String cls, String head, List<Resolution> resolved) {
        for (Resolution resolution : resolved) {
            Referent referent = resolution.referent();
            if (name != null ? name.equals(referent.name) : referent.name == null && Objects.equals(referent.cls, cls)
                                                 && (referent.head == null || head == null || referent.head.equals(head))) return referent;
        }
        if (name != null)
            for (int box = boxes.size() - 1; box >= 0; box--)
                for (Referent referent : boxes.get(box).referents()) if (name.equals(referent.name)) return referent;
        return null;
    }

    //=======================================
    /**
     * Collect the accessible conjuncts of a formula (inside exists, and, holdsDuring) and the
     * variables quantified on the way. Side effect: adds to the lists.
     *
     * @param term the formula, as a tree
     * @param atoms the accessible atomic formulas
     * @param vars the variables quantified at the top
     */
    private static void accessible(Object term, List<Object> atoms, Set<String> vars) {
        if (!(term instanceof List<?> list) || list.isEmpty()) return;
        Object head = list.get(0);
        if ("exists".equals(head) && list.size() == 3) {
            if (list.get(1) instanceof List<?> declared) for (Object value : declared) vars.add(String.valueOf(value));
            accessible(list.get(2), atoms, vars);
        } else if ("and".equals(head)) {
            for (Object item : list.subList(1, list.size())) accessible(item, atoms, vars);
        } else if ("holdsDuring".equals(head) && list.size() == 3) {
            accessible(list.get(2), atoms, vars);
        } else if (head instanceof String op && Set.of("not", "=>", "<=>", "or", "forall").contains(op)) {
            // not accessible
        } else atoms.add(list);
    }

    //=======================================
    /**
     * Decide whether a constant in an atomic formula is an entity that can be referred to: a
     * capitalized symbol that is not a class, an attribute, a relation or a time.
     *
     * @param item the constant
     * @param atom the atomic formula
     * @return true for an entity
     */
    private boolean isEntityConstant(String item, List<?> atom) {
        if (item.startsWith("?") || item.startsWith("\"") || !Character.isUpperCase(item.charAt(0))) return false;
        if (tax.isClass(item)) return false;
        String rel = String.valueOf(atom.get(0));
        if (rel.equals("instance") || rel.equals("names")) return true;
        return tax.isKnown(item) && !tax.isInstance(item, "Attribute") && !tax.isInstance(item, "Relation")
               && !tax.isInstance(item, "TimePosition");
    }

    //=======================================
    /**
     * Decide whether a class is of events, times or attributes, which pronouns do not refer
     * to.
     *
     * @param cls the class
     * @return true if so
     */
    private boolean isEvent(String cls) {
        return cls.equals("Process") || tax.isSubclass(cls, "Process") || tax.isSubclass(cls, "TimePosition")
               || cls.equals("TimeInterval") || tax.isSubclass(cls, "Attribute");
    }

    //=======================================
    /**
     * Find the sex of a referent: a first name's, or Man, Boy, Woman, Girl and the like; '?'
     * for other people and animals, 'N' for things.
     *
     * @param cls its class
     * @param name its name, or null
     * @return 'M', 'F', '?' or 'N'
     */
    private char genderOf(String cls, String name) {
        if (name != null) {
            String sex = grammar.gender(name.split("\\s+")[0].toLowerCase());
            if ("M".equals(sex)) return 'M';
            if ("F".equals(sex)) return 'F';
        }
        for (String male : new String[]{"Man", "Boy", "Male"}) if (cls.equals(male) || tax.isSubclass(cls, male)) return 'M';
        for (String female : new String[]{"Woman", "Girl", "Female"}) if (cls.equals(female) || tax.isSubclass(cls, female)) return 'F';
        if (cls.equals("Human") || tax.isSubclass(cls, "Human") || tax.isSubclass(cls, "Animal")) return '?';
        return 'N';
    }

    //=======================================
    /**
     * Find the noun of a sentence that names a class: two-word phrases first ("ice cream"
     * before "cream").
     *
     * @param english the sentence
     * @param cls the class
     * @param parser the parser, for singular forms
     * @return the phrase, or null
     */
    private String headIn(String english, String cls, Parser parser) {
        String[] words = english.toLowerCase().split("[^a-z'-]+");
        for (int count = 2; count >= 1; count--)                              // "ice cream" before "cream"
            for (int index = 0; index + count <= words.length; index++) {
                String phrase = String.join(" ", Arrays.copyOfRange(words, index, index + count));
                if (phrase.isBlank()) continue;
                List<String> forms = new ArrayList<>(List.of(phrase));
                if (count == 1) forms.addAll(parser.singularsOf(phrase));
                for (String form : forms) if (grammar.lookupTerm(form).contains(cls)) return phrase;
            }
        return null;
    }

    //=======================================
    /**
     * Decide whether a noun is plural.
     *
     * @param head the noun, or null
     * @param parser the parser
     * @return true if it has a singular form different from itself
     */
    private boolean pluralHead(String head, Parser parser) {
        if (head == null) return false;
        return !singular(head, parser).equals(head);
    }

    //=======================================
    /**
     * The singular of a noun, if the lexicon has one.
     *
     * @param head the noun
     * @param parser the parser
     * @return the singular, or the noun itself
     */
    private String singular(String head, Parser parser) {
        for (String form : parser.singularsOf(head)) if (!form.equals(head) && !grammar.lookupTerm(form).isEmpty()) return form;
        return head;
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("Discourse class: the referents of earlier sentences, and the pronouns that refer to them");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  r <grammar> \"<sentence>\"... \"<last sentence>\" - translate the sentences in turn, then");
        System.out.println("      resolve the pronouns of the last one; print each discourse box and the rewrite");
        System.out.println("  p \"<sentence>\" - print the positions of the pronouns of a sentence");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; too few arguments or -h prints the help
     * @throws java.io.IOException if the grammar cannot be read
     */
    public static void main(String[] args) throws java.io.IOException {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        if (args[0].equals("-p")) {
            for (int[] pos : pronouns(Tokenizer.tokenize(args[1]).toArray(new String[0]))) System.out.println(pos[0]);
            return;
        }
        if (!args[0].equals("-r") || args.length < 4) {
            showHelp();
            return;
        }
        Grammar grammar = Main.loadGrammar(java.nio.file.Path.of(args[1]));
        Parser parser = new Parser(grammar);
        Discourse discourse = new Discourse(grammar);
        for (int index = 2; index < args.length - 1; index++) {
            List<Parser.Result> results = parser.parse(args[index]);
            if (results.isEmpty()) { System.out.println("no translation of: " + args[index]); return; }
            Box box = discourse.add(index - 1, args[index], results.get(0).kif, results.get(0).heads,
                                    tenseOf(args[index], parser), parser);
            if (box != null) System.out.println(box.show());
        }
        String last = args[args.length - 1];
        Rewrite rewrite = discourse.resolve(last, parser, tenseOf(last, parser));
        if (rewrite == null) { System.out.println("no pronoun resolved in: " + last); return; }
        System.out.println("read as: " + rewrite.sentence());
        for (Resolution resolution : rewrite.resolutions())
            System.out.println("  " + resolution.pronoun() + " = " + resolution.referent().describe());
    }
}
