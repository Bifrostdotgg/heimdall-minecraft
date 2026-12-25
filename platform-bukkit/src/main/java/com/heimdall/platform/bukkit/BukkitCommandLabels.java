package com.heimdall.platform.bukkit;

import com.heimdall.core.log.HeimdallLogger;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;

/**
 * The other names a typed command goes by on this server, from the server's own command map.
 *
 * <p>The blocked-command list names commands, and a player can type any alias of one. Only the
 * command map knows which command a word runs: it depends on the plugins installed and on which of
 * them won a contested label.
 *
 * <p>A command's own name always counts. One of its aliases counts only while that word really runs
 * this command: a plugin that asked for {@code r} and lost it to another plugin's reply command is
 * not a reply command.
 */
final class BukkitCommandLabels {

    /** What a label (lower-cased, namespace kept) runs, or {@code null}. */
    private final Function<String, Command> lookup;

    BukkitCommandLabels(Function<String, Command> lookup) {
        this.lookup = lookup;
    }

    /** Bound to the running server. Where its command map cannot be reached, plugin commands only. */
    static BukkitCommandLabels create(HeimdallLogger logger) {
        final CommandMap map = commandMap(Bukkit.getServer());
        if (map == null) {
            logger.warn("cannot reach the server's command map; a muted player's command aliases are "
                    + "recognised for ordinary plugin commands only");
        }
        return new BukkitCommandLabels(new Function<String, Command>() {
            @Override
            public Command apply(String label) {
                return map == null ? Bukkit.getPluginCommand(label) : map.getCommand(label);
            }
        });
    }

    /**
     * The names {@code line}'s command goes by, or an empty list for an unknown command. Never
     * throws: a command object is another plugin's code, and without an answer the typed word is
     * still tested.
     */
    List<String> of(String line) {
        try {
            String word = firstWord(line);
            Command command = word.isEmpty() ? null : lookup.apply(word);
            if (command == null) {
                return Collections.emptyList();
            }
            List<String> names = new ArrayList<String>();
            names.add(command.getName());
            List<String> aliases = command.getAliases();
            if (aliases != null) {
                for (String alias : aliases) {
                    if (alias != null && lookup.apply(alias.toLowerCase(Locale.ROOT)) == command) {
                        names.add(alias);
                    }
                }
            }
            return names;
        } catch (Throwable broken) {
            return Collections.emptyList();
        }
    }

    private static String firstWord(String line) {
        String text = line == null ? "" : line.trim();
        if (text.startsWith("/")) {
            text = text.substring(1);
        }
        return text.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
    }

    /** CraftServer has always had the getter; the Bukkit interface has not. */
    private static CommandMap commandMap(Server server) {
        try {
            Object map = server.getClass().getMethod("getCommandMap").invoke(server);
            if (map instanceof CommandMap) {
                return (CommandMap) map;
            }
        } catch (Throwable missing) {
            // Try the plugin manager's own reference.
        }
        try {
            Object manager = server.getPluginManager();
            Field field = manager.getClass().getDeclaredField("commandMap");
            field.setAccessible(true);
            Object map = field.get(manager);
            return map instanceof CommandMap ? (CommandMap) map : null;
        } catch (Throwable unreachable) {
            return null;
        }
    }
}
