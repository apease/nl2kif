package englishtokif;

import java.util.*;

/**
 * Word lists and small helpers for proper names that are in neither SUMO nor WordNet. A
 * name is a run of capitalized words ("Narendra Modi", "Roaring Creek", "Acme Widget
 * Inc."), possibly with lower-case connecting words inside ("Bank of Ireland"). The
 * {@link Parser} guesses the type of such a name from these lists, most specific evidence
 * first:
 * <ol>
 *   <li>a courtesy title or an office before the name ("Dr.", "President") makes it a Human;</li>
 *   <li>a company suffix ("Inc", "Ltd", "Corp") makes it a Corporation;</li>
 *   <li>a final common noun that names a SUMO class ("Creek", "University", "Party"), or an
 *       initial one for places named that way ("Lake Tahoe", "Mount Rainier"), gives that class;</li>
 *   <li>otherwise a two- or three-word name is most likely a person's;</li>
 *   <li>a single unknown capitalized word gets no type, or Human as a weaker guess, and the
 *       type restrictions on the arguments of the verb's relations choose between them.</li>
 * </ol>
 * The guessed classes are checked against the SUMO class hierarchy by the caller. The
 * class holds only constant word lists; its helpers are {@link #capitalized}, {@link #bare}
 * and {@link #initials}.
 */
final class NamedEntities {
    //=======================================
    /**
     * Not used: the class has only static members.
     */
    private NamedEntities() {}

    /** Words before a name that make it a person's; the title is not part of the name. */
    static final Set<String> COURTESY_TITLES = Set.of("mr", "mrs", "ms", "miss", "dr", "prof", "sir", "dame", "mx");

    /** Offices and ranks before a name: a person, with the title kept out of the name. */
    static final Set<String> OFFICE_TITLES = Set.of("president", "senator", "governor", "king", "queen", "prince",
        "princess", "general", "captain", "professor", "judge", "justice", "mayor", "minister", "chancellor",
        "sheikh", "pope", "bishop", "rabbi", "imam", "lord", "lady", "colonel", "sergeant", "lieutenant",
        "admiral", "commissioner", "ambassador", "chairman", "chairwoman", "detective", "officer", "father",
        "sister", "brother", "saint", "st", "uncle", "aunt", "coach");

    /** Final words of company names. */
    static final Set<String> COMPANY_SUFFIXES = Set.of("inc", "incorporated", "corp", "corporation", "ltd",
        "limited", "llc", "plc", "co", "company", "gmbh", "ag", "sa", "llp", "group", "holdings");

    /** First words of place names whose kind comes first ("Lake Tahoe"). */
    static final Set<String> PLACE_PREFIXES = Set.of("lake", "mount", "mt", "fort", "cape", "port", "gulf", "bay",
        "isle", "island", "river", "camp", "point", "glacier", "loch", "mountains", "sea");

    /** Lower-case words that may occur inside a name. */
    static final Set<String> CONNECTIVES = Set.of("of", "the", "de", "del", "la", "le", "van", "von", "der", "den",
        "da", "di", "du", "al", "bin", "ibn", "and", "&", "y");

    /** Some common given names from outside the English-speaking world, for names the first-name list lacks. */
    static final Set<String> EXTRA_GIVEN_NAMES = Set.of("narendra", "xi", "vladimir", "emmanuel", "olaf", "angela",
        "jacinda", "recep", "shinzo", "fumio", "luiz", "inacio", "cyril", "volodymyr", "giorgia", "pedro", "justin",
        "rishi", "keir", "mohammed", "muhammad", "ahmed", "ali", "fatima", "hassan", "hussein", "omar", "yusuf",
        "wei", "li", "ming", "hiroshi", "yuki", "akira", "kenji", "sanjay", "rahul", "priya", "amit", "sunil",
        "raj", "arjun", "deepak", "anil", "vijay", "lakshmi", "chen", "jin", "seo", "min", "joon", "olu", "chinedu",
        "kwame", "kofi", "ama", "nelson", "thabo", "jacob", "boris", "sergei", "dmitri", "ivan", "igor", "olga",
        "natasha", "pierre", "jacques", "francois", "jean", "giuseppe", "giovanni", "matteo", "lorenzo", "sven",
        "lars", "bjorn", "ingrid", "hans", "jurgen", "klaus", "wolfgang", "helmut", "gerhard", "javier", "jose",
        "carlos", "luis", "miguel", "juan", "alejandro", "diego", "lula", "andres", "manuel", "benjamin", "yair",
        "naftali", "abdel", "fattah", "bashar", "kim", "moon", "yoon", "shehbaz", "imran", "nawaz", "benazir");

    /**
     * A guess about a name: the SUMO class (null: no type), the name, whether the referent is
     * a person, the evidence for the guess, and a score adjustment for the reading that uses it.
     */
    record Guess(String cls, String name, boolean person, String why, double score) {}

    //=======================================
    /**
     * Decide whether a word is capitalized like part of a name ("Modi", "O'Brien",
     * "McDonald's", "AT&T").
     *
     * @param tok the word
     * @return true if the word starts with an upper-case letter
     */
    static boolean capitalized(String tok) {
        return !tok.isEmpty() && Character.isUpperCase(tok.charAt(0)) && Character.isLetter(tok.charAt(0));
    }

    //=======================================
    /**
     * Remove the final period of an abbreviation: "dr." becomes "dr", "inc." becomes "inc".
     *
     * @param low the lower-case word
     * @return the word without a final period
     */
    static String bare(String low) {
        return low.endsWith(".") ? low.substring(0, low.length() - 1) : low;
    }

    //=======================================
    /**
     * Make the initials of a name, used to name a readable variable: "Roaring Creek" gives "RC".
     *
     * @param name the name, as words separated by spaces
     * @return the upper-case initials of its capitalized words, or "N" if there are none
     */
    static String initials(String name) {
        StringBuilder sb = new StringBuilder();
        for (String word : name.split("\\s+"))
            if (!word.isEmpty() && Character.isUpperCase(word.charAt(0))) sb.append(word.charAt(0));
        return sb.length() == 0 ? "N" : sb.toString();
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("NamedEntities class: word lists and helpers for guessing the type of a proper name");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  w <word> - say which of the name word lists the word is in");
        System.out.println("  i \"<name>\" - print the initials used to make a variable for the name");
        System.out.println("  c <word> - say whether the word is capitalized like part of a name");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its argument; no arguments or -h prints the help
     */
    public static void main(String[] args) {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        String text = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        switch (args[0]) {
            case "-w" -> {
                String word = bare(text.toLowerCase());
                Map<String, Set<String>> lists = new LinkedHashMap<>();
                lists.put("courtesy title", COURTESY_TITLES);
                lists.put("office title", OFFICE_TITLES);
                lists.put("company suffix", COMPANY_SUFFIXES);
                lists.put("place prefix", PLACE_PREFIXES);
                lists.put("connective", CONNECTIVES);
                lists.put("extra given name", EXTRA_GIVEN_NAMES);
                boolean found = false;
                for (Map.Entry<String, Set<String>> entry : lists.entrySet())
                    if (entry.getValue().contains(word)) { System.out.println(word + ": " + entry.getKey()); found = true; }
                if (!found) System.out.println(word + ": in none of the lists");
            }
            case "-i" -> System.out.println(initials(text));
            case "-c" -> System.out.println(text + (capitalized(text) ? " is" : " is not") + " capitalized like a name");
            default -> showHelp();
        }
    }
}
