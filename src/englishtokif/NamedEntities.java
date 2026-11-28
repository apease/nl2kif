package englishtokif;

import java.util.*;

/**
 * Named-entity recognition for proper names that are in neither SUMO nor
 * WordNet. A name is a run of capitalized words ("Narendra Modi", "Roaring
 * Creek", "Acme Widget Inc."), possibly with lower-case connectives inside
 * ("Bank of Ireland"). Its type is guessed, most specific evidence first:
 * <ol>
 *   <li>a courtesy title or office before the name ("Dr.", "President") → Human;</li>
 *   <li>a company suffix ("Inc", "Ltd", "Corp") → Corporation;</li>
 *   <li>a final common noun that names a SUMO class ("Creek", "University", "Party"),
 *       or an initial one for places named that way ("Lake Tahoe", "Mount Rainier");</li>
 *   <li>otherwise a two- or three-word name is most likely a person's;</li>
 *   <li>a single unknown capitalized word gets no type, or Human as a weaker guess,
 *       and the verb's case-role restrictions choose between them.</li>
 * </ol>
 * The class guesses are checked against the taxonomy by the caller.
 */
final class NamedEntities {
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

    /** A guess: the KIF class (null: no type), whether the referent is one individual named by a constant, and a score adjustment. */
    record Guess(String cls, String name, boolean person, String why, double score) {}

    /** Is the token capitalized like part of a name ("Modi", "O'Brien", "McDonald's", "AT&T")? */
    static boolean capitalized(String tok) {
        return !tok.isEmpty() && Character.isUpperCase(tok.charAt(0)) && Character.isLetter(tok.charAt(0));
    }

    /** Strip a trailing period from abbreviations: "Dr." → "dr", "Inc." → "inc". */
    static String bare(String low) {
        return low.endsWith(".") ? low.substring(0, low.length() - 1) : low;
    }

    /** Initials of a name for a readable variable: "Roaring Creek" → "RC". */
    static String initials(String name) {
        StringBuilder sb = new StringBuilder();
        for (String w : name.split("\\s+"))
            if (!w.isEmpty() && Character.isUpperCase(w.charAt(0))) sb.append(w.charAt(0));
        return sb.length() == 0 ? "N" : sb.toString();
    }
}
