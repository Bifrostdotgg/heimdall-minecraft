package com.heimdall.core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the raw text of {@code bootstrap.yml} says about the two switches that keep dashboard console
 * commands off this server: {@code remoteCommands} and {@code console} in {@code disabledModules}.
 *
 * <p>Looks at the text and not only at the parsed document, because the parser hides exactly the
 * cases that matter here: it keeps the last of two duplicate keys, folds {@code remoteCommands:false}
 * into the line above or rejects the whole file for it, and yields nothing at all for a file broken
 * somewhere else. In each of those the owner has written that they want the commands off.
 *
 * <p>Only the exact key counts, in any capitalisation and wherever a key can stand: nested, in a list
 * or in {@code {flow: style}}. A longer key or a sentence that contains the word is something else.
 */
final class OwnerSwitches {

    private static final String REMOTE_COMMANDS = "remoteCommands";
    private static final String DISABLED_MODULES = "disabledModules";

    /** The line breaks SnakeYAML recognises. */
    private static final Pattern LINE_BREAK = Pattern.compile("\r\n|[\r\n\u0085\u2028\u2029]");

    /** The only spelling of the entry that means on. */
    private static final Pattern PLAINLY_ON = Pattern.compile(
            "\\s*[\"']?remotecommands[\"']?\\s*:\\s+([\"']?)(?:true|yes|on)\\1\\s*",
            Pattern.CASE_INSENSITIVE);

    /** An off written without the colon. */
    private static final Pattern BARE_OFF =
            Pattern.compile("\\s+(?:false|no|off)\\s*", Pattern.CASE_INSENSITIVE);

    /** A line that starts with some key. */
    private static final Pattern ANY_KEY = Pattern.compile("\\s*[^\\s\\-#:][^:]*:(?:\\s.*)?");

    /** Where the next key of a flow mapping starts. {@code console:} is a list gone wrong. */
    private static final Pattern NEXT_FLOW_KEY = Pattern.compile(
            ",\\s*+(?![\"']?console\\b)[^,:]+:", Pattern.CASE_INSENSITIVE);

    /** Invisible characters, which the parser would make part of the key. */
    private static final Pattern INVISIBLE = Pattern.compile("\\p{Cf}");
    private static final Pattern ODD_SPACE = Pattern.compile("\\p{Z}");

    private static final Pattern CONSOLE =
            Pattern.compile("(?<![\\w-])console(?![\\w-])", Pattern.CASE_INSENSITIVE);

    private OwnerSwitches() {
    }

    /** The 1-based lines with a {@code remoteCommands} entry that does not plainly turn it on. */
    static List<Integer> remoteCommandsOffLines(String text) {
        List<Integer> found = new ArrayList<Integer>();
        String[] lines = LINE_BREAK.split(text, -1);
        for (int i = 0; i < lines.length; i++) {
            String code = withoutComment(lines[i]);
            if (!valuesOf(visible(code), REMOTE_COMMANDS).isEmpty() && !PLAINLY_ON.matcher(code).matches()) {
                found.add(Integer.valueOf(i + 1));
            }
        }
        return found;
    }

    /**
     * The 1-based lines that name the console module under a {@code disabledModules} key: on the
     * key's own line, or below it as a list.
     */
    static List<Integer> consoleDisabledLines(String text) {
        List<Integer> found = new ArrayList<Integer>();
        String[] lines = LINE_BREAK.split(text, -1);
        // How far the key of the list being read is indented, or -1 outside one.
        int listIndent = -1;
        boolean open = false;
        for (int i = 0; i < lines.length; i++) {
            String code = visible(withoutComment(lines[i]));
            List<String> values = valuesOf(code, DISABLED_MODULES);
            boolean named = false;
            if (!values.isEmpty()) {
                listIndent = indentOf(code);
                for (String value : values) {
                    named |= namesConsole(value);
                    open = value.indexOf('[') >= 0 && value.indexOf(']') < 0;
                }
            } else if (listIndent >= 0 && !code.trim().isEmpty()) {
                int indent = indentOf(code);
                boolean item = code.trim().charAt(0) == '-';
                if ((indent <= listIndent && !item && ANY_KEY.matcher(code).matches())
                        || (indent == 0 && !item && !open)) {
                    listIndent = -1;
                } else {
                    named = namesConsole(code);
                    open &= code.indexOf(']') < 0;
                }
            }
            if (named) {
                found.add(Integer.valueOf(i + 1));
            }
        }
        return found;
    }

    /**
     * What follows each occurrence of exactly {@code key}, as a key, on one line.
     *
     * <p>A key stands first on the line, after list or tag markers if any, or in flow style after
     * <code>{</code>, {@code [} or a comma. It is followed by a colon; a line that starts with it and
     * has none is the owner having forgotten it.
     */
    private static List<String> valuesOf(String code, String key) {
        List<String> found = new ArrayList<String>();
        boolean keyCanStart = true;
        boolean first = true;
        int depth = 0;
        char quote = 0;
        char previous = ':';
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (Character.isWhitespace(c)) {
                continue;
            }
            if (keyCanStart) {
                int end = endOfKey(code, i, key);
                if (end >= 0 && isKey(code, i, end, first)) {
                    String value = code.substring(end);
                    Matcher next = NEXT_FLOW_KEY.matcher(value);
                    found.add(next.find() ? value.substring(0, next.start()) : value);
                    i = end - 1;
                    keyCanStart = false;
                    previous = 'x';
                    continue;
                }
                if (((c == '-' || c == '?') && spaceAt(code, i + 1)) || c == '!' || c == '&') {
                    // A list or key marker, or a tag or anchor: the key can still follow it.
                    while (!spaceAt(code, i + 1)) {
                        i++;
                    }
                    continue;
                }
            }
            boolean valueCanStart = ":,[{-".indexOf(previous) >= 0;
            first = false;
            keyCanStart = false;
            if ((c == '{' || c == '[') && valueCanStart) {
                depth++;
                keyCanStart = true;
            } else if (c == '}' || c == ']') {
                depth--;
            } else if (c == ',') {
                // Outside brackets opened on this line only a quoted key counts, as in JSON.
                String rest = code.substring(i + 1).trim();
                keyCanStart = depth > 0 || rest.startsWith("\"") || rest.startsWith("'");
            } else if ((c == '"' || c == '\'') && valueCanStart) {
                quote = c;
            }
            previous = c;
        }
        return found;
    }

    /** The index after {@code key} and its quotes if exactly that key starts at {@code start}. */
    private static int endOfKey(String code, int start, String key) {
        char quote = code.charAt(start);
        boolean quoted = quote == '"' || quote == '\'';
        int from = quoted ? start + 1 : start;
        int end = from + key.length();
        if (!code.regionMatches(true, from, key, 0, key.length())) {
            return -1;
        }
        if (quoted) {
            return end < code.length() && code.charAt(end) == quote ? end + 1 : -1;
        }
        return spaceAt(code, end) || ":=,]}".indexOf(code.charAt(end)) >= 0 ? end : -1;
    }

    private static boolean isKey(String code, int start, int end, boolean first) {
        String rest = code.substring(end);
        String trimmed = rest.trim();
        if (trimmed.startsWith(":") || trimmed.startsWith("=")) {
            return true;
        }
        if (!first) {
            return false;
        }
        return BARE_OFF.matcher(rest).matches()
                || (code.lastIndexOf('?', start) >= 0 && trimmed.isEmpty())
                || (start == 0 && trimmed.indexOf(':') < 0);
    }

    private static String visible(String code) {
        return ODD_SPACE.matcher(INVISIBLE.matcher(code).replaceAll("")).replaceAll(" ");
    }

    private static boolean spaceAt(String code, int index) {
        return index >= code.length() || Character.isWhitespace(code.charAt(index));
    }

    private static int indentOf(String code) {
        int indent = 0;
        while (indent < code.length() && Character.isWhitespace(code.charAt(indent))) {
            indent++;
        }
        return indent;
    }

    /** Whether a list of module ids, however it is separated, includes the console module. */
    static boolean namesConsole(String ids) {
        return CONSOLE.matcher(ids).find();
    }

    /** The line without its YAML comment: a {@code #} outside quotes, first or after a space. */
    private static String withoutComment(String line) {
        char quote = 0;
        char previous = ':';
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return line.substring(0, i);
            } else if ((c == '"' || c == '\'') && ":,[{-".indexOf(previous) >= 0) {
                // Only where a value or key can start: an apostrophe inside a word opens nothing.
                quote = c;
            }
            if (!Character.isWhitespace(c)) {
                previous = c;
            }
        }
        return line;
    }
}
