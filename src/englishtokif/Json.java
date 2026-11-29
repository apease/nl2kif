package englishtokif;

import java.util.*;

/**
 * Just enough JSON (JavaScript Object Notation, the text format of web services) for
 * talking to a large language model server: quoting strings and reading replies.
 *
 * Major methods: {@link #quote} writes a string literal, {@link #parse} reads a value, and
 * {@link #get} follows a path of keys and indexes into a value read. Used by
 * {@link LlmClient}. The class has no state.
 */
final class Json {
    //=======================================
    /**
     * Not used: the class has only static methods.
     */
    private Json() {}

    //=======================================
    /**
     * Write text as a JSON string literal, escaping quotes, backslashes and control characters.
     *
     * @param text the text
     * @return the literal, with its double quotes
     */
    static String quote(String text) {
        StringBuilder sb = new StringBuilder("\"");
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
                }
            }
        }
        return sb.append('"').toString();
    }

    //=======================================
    /**
     * Read a JSON text.
     *
     * @param text the JSON text
     * @return the value: a Map (for an object, keys in order), a List, a String, a Double, a
     *         Boolean or null
     * @throws IllegalArgumentException if the text is not one well-formed JSON value
     */
    static Object parse(String text) {
        Json.Reader reader = new Json.Reader(text);
        reader.ws();
        Object node = reader.value();
        reader.ws();
        if (reader.pos != text.length()) throw new IllegalArgumentException("trailing characters in JSON at " + reader.pos);
        return node;
    }

    //=======================================
    /**
     * Follow a path of keys and indexes into a value read by {@link #parse}, as in
     * get(json, "choices", 0, "message", "content").
     *
     * @param json the value
     * @param path the steps: a String key for an object, an Integer index for a list
     * @return the value at the end of the path, or null if a step does not apply
     */
    static Object get(Object json, Object... path) {
        Object cur = json;
        for (Object step : path) {
            if (step instanceof String key && cur instanceof Map<?, ?> map) cur = map.get(key);
            else if (step instanceof Integer index && cur instanceof List<?> list && index < list.size()) cur = list.get(index);
            else return null;
        }
        return cur;
    }

    /**
     * A reader of one JSON text: the text and the position reached in it. Each method reads
     * one kind of value at the current position and moves the position past it.
     */
    private static final class Reader {
        final String text;
        int pos;

        //=======================================
        /**
         * Start reading a text at its beginning.
         *
         * @param text the JSON text
         */
        Reader(String text) { this.text = text; }

        //=======================================
        /**
         * Skip whitespace. Side effect: moves the position past it.
         */
        void ws() { while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++; }

        //=======================================
        /**
         * Read the value at the current position. Side effect: moves the position past it.
         *
         * @return the value, as for {@link Json#parse}
         * @throws IllegalArgumentException at the end of the text or at a character that starts no value
         */
        Object value() {
            if (pos >= text.length()) throw new IllegalArgumentException("unexpected end of JSON");
            char ch = text.charAt(pos);
            if (ch == '{') return object();
            if (ch == '[') return array();
            if (ch == '"') return string();
            if (text.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (text.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (text.startsWith("null", pos)) { pos += 4; return null; }
            int start = pos;
            while (pos < text.length() && "+-0123456789.eE".indexOf(text.charAt(pos)) >= 0) pos++;
            if (start == pos) throw new IllegalArgumentException("bad JSON at " + pos);
            return Double.parseDouble(text.substring(start, pos));
        }

        //=======================================
        /**
         * Read an object; the position is at its opening brace. Side effect: moves the position
         * past the closing brace.
         *
         * @return the object's members, in order
         * @throws IllegalArgumentException if the object is malformed
         */
        Map<String, Object> object() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; ws();
            if (text.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                ws();
                String key = string();
                ws();
                if (text.charAt(pos++) != ':') throw new IllegalArgumentException("expected : in JSON at " + pos);
                ws();
                map.put(key, value());
                ws();
                char ch = text.charAt(pos++);
                if (ch == '}') return map;
                if (ch != ',') throw new IllegalArgumentException("expected , or } in JSON at " + pos);
            }
        }

        //=======================================
        /**
         * Read an array; the position is at its opening bracket. Side effect: moves the position
         * past the closing bracket.
         *
         * @return the array's elements, in order
         * @throws IllegalArgumentException if the array is malformed
         */
        List<Object> array() {
            List<Object> list = new ArrayList<>();
            pos++; ws();
            if (text.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                ws();
                list.add(value());
                ws();
                char ch = text.charAt(pos++);
                if (ch == ']') return list;
                if (ch != ',') throw new IllegalArgumentException("expected , or ] in JSON at " + pos);
            }
        }

        //=======================================
        /**
         * Read a string literal, decoding its escapes; the position is at its opening quote. Side
         * effect: moves the position past the closing quote.
         *
         * @return the string
         * @throws IllegalArgumentException if no string starts at the position
         */
        String string() {
            if (text.charAt(pos) != '"') throw new IllegalArgumentException("expected a string in JSON at " + pos);
            pos++;
            StringBuilder sb = new StringBuilder();
            while (true) {
                char ch = text.charAt(pos++);
                if (ch == '"') return sb.toString();
                if (ch != '\\') { sb.append(ch); continue; }
                char escaped = text.charAt(pos++);
                switch (escaped) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> { sb.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16)); pos += 4; }
                    default -> sb.append(escaped);
                }
            }
        }
    }

    //=======================================
    /**
     * Print the command line options of this class.
     */
    static void showHelp() {

        System.out.println("Json class: quote strings as JSON and read JSON text");
        System.out.println("  options (with a leading '-'):");
        System.out.println("  h - show this help screen");
        System.out.println("  q \"<text>\" - print the text as a JSON string literal");
        System.out.println("  p '<json>' - read the JSON text and print the value read");
        System.out.println("  g '<json>' <key or index>... - print the value at the path of keys and indexes");
    }

    //=======================================
    /**
     * Run the command line interface, for use as a utility and for testing: see
     * {@link #showHelp}.
     *
     * @param args the option and its arguments; no arguments or -h prints the help
     */
    public static void main(String[] args) {

        if (args == null || args.length < 2 || args[0].equals("-h")) {
            showHelp();
            return;
        }
        switch (args[0]) {
            case "-q" -> System.out.println(quote(String.join(" ", Arrays.copyOfRange(args, 1, args.length))));
            case "-p" -> System.out.println(parse(args[1]));
            case "-g" -> {
                Object[] path = new Object[args.length - 2];
                for (int index = 2; index < args.length; index++)
                    path[index - 2] = args[index].matches("\\d+") ? (Object) Integer.valueOf(args[index]) : args[index];
                System.out.println(get(parse(args[1]), path));
            }
            default -> showHelp();
        }
    }
}
