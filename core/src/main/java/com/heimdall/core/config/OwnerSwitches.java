package com.heimdall.core.config;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What the raw text of {@code bootstrap.yml} says about the two switches that keep dashboard console
 * commands off this server: {@code remoteCommands} and {@code console} in {@code disabledModules}.
 *
 * <p>Looks at the text and not only at the parsed document, because the parser hides exactly the
 * cases that matter here: it keeps the last of two duplicate keys, folds {@code remoteCommands:false}
 * into the line above or rejects the whole file for it, and yields nothing at all for a file broken
 * somewhere else. In each of those the owner has written that they want the commands off.
 */
final class OwnerSwitches {

    private static final String REMOTE_COMMANDS = "remotecommands";
    private static final String DISABLED_MODULES = "disabledmodules";

    /** The line breaks SnakeYAML recognises. */
    private static final Pattern LINE_BREAK = Pattern.compile("\r\n|[\r\n\u0085\u2028\u2029]");

    /** The only spelling of the entry that means on. */
    private static final Pattern PLAINLY_ON = Pattern.compile(
            "\\s*[\"']?remotecommands[\"']?\\s*:\\s+([\"']?)(?:true|yes|on)\\1\\s*",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CONSOLE =
            Pattern.compile("(?<![\\w-])console(?![\\w-])", Pattern.CASE_INSENSITIVE);

    private OwnerSwitches() {
    }

    /** The 1-based lines that mention {@code remoteCommands} without plainly turning it on. */
    static List<Integer> remoteCommandsOffLines(String text) {
        List<Integer> found = new ArrayList<Integer>();
        String[] lines = LINE_BREAK.split(text, -1);
        for (int i = 0; i < lines.length; i++) {
            String code = withoutComment(lines[i]);
            if (code.toLowerCase(java.util.Locale.ROOT).contains(REMOTE_COMMANDS)
                    && !PLAINLY_ON.matcher(code).matches()) {
                found.add(Integer.valueOf(i + 1));
            }
        }
        return found;
    }

    /** Whether any {@code disabledModules} line names the console module. */
    static boolean disablesConsole(String text) {
        for (String line : LINE_BREAK.split(text, -1)) {
            String code = withoutComment(line);
            int key = code.toLowerCase(java.util.Locale.ROOT).indexOf(DISABLED_MODULES);
            if (key >= 0 && namesConsole(code.substring(key + DISABLED_MODULES.length()))) {
                return true;
            }
        }
        return false;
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
