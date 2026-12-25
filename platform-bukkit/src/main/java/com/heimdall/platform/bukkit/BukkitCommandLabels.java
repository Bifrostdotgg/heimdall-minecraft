package com.heimdall.platform.bukkit;

import com.heimdall.core.log.HeimdallLogger;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.plugin.Plugin;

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
 *
 * <p><strong>What this cannot see.</strong> Current Paper keeps vanilla commands, and commands plugins
 * register through its Brigadier API, in a tree of its own. The command map builds a new wrapper
 * object for one on every lookup, and the wrapper for an alias carries that alias as its own name
 * and nothing about the command it points to. Vanilla's messaging aliases are therefore a fixed
 * table here ({@link #VANILLA}), used only for a word that runs a vanilla command or that the map
 * does not know, and an alias of a plugin's Brigadier command is matched only as typed.
 */
final class BukkitCommandLabels {

    /** Vanilla's own names for the commands that send a message, each set being one command. */
    private static final List<List<String>> VANILLA = Collections.unmodifiableList(Arrays.asList(
            Arrays.asList("msg", "tell", "w"),
            Arrays.asList("teammsg", "tm")));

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
     * The names {@code line}'s command goes by, or an empty list when none is known. Never
     * throws: a command object is another plugin's code, and without an answer the typed word is
     * still tested.
     */
    List<String> of(String line) {
        try {
            String word = firstWord(line);
            Command command = word.isEmpty() ? null : lookup.apply(word);
            List<String> names = new ArrayList<String>();
            if (command == null || isVanilla(command)) {
                names.addAll(vanillaNames(word));
            }
            if (command == null) {
                return names;
            }
            names.add(command.getName());
            List<String> aliases = command.getAliases();
            if (aliases != null) {
                for (String alias : aliases) {
                    if (alias != null
                            && same(lookup.apply(alias.toLowerCase(Locale.ROOT)), command)) {
                        names.add(alias);
                    }
                }
            }
            return names;
        } catch (Throwable broken) {
            return Collections.emptyList();
        }
    }

    /**
     * Whether two lookups found one command. Usually the same object. Where the map builds a
     * wrapper per lookup it never is, so then: the same kind of object, of the same name, declared
     * by the same plugin.
     */
    private static boolean same(Command found, Command command) {
        if (found == command) {
            return true;
        }
        return found != null && command != null
                && found.getClass() == command.getClass()
                && withoutNamespace(found.getName()).equals(withoutNamespace(command.getName()))
                && pluginOf(found) == pluginOf(command);
    }

    /** The plugin that says it declared this command, or {@code null}: vanilla never has one. */
    private static Plugin pluginOf(Command command) {
        return command instanceof PluginIdentifiableCommand
                ? ((PluginIdentifiableCommand) command).getPlugin() : null;
    }

    /**
     * Whether the server itself marks this as a vanilla command: CraftBukkit and Paper hold those in
     * a {@code VanillaCommandWrapper}, before 1.13 a kind of {@code VanillaCommand}. A plugin's
     * Brigadier command on Paper is held in a subclass of the wrapper that names its plugin, and a
     * plugin can put a plain {@link Command} in the map that names none, so neither the class nor
     * the missing plugin is enough alone.
     */
    private static boolean isVanilla(Command command) {
        for (Class<?> type = command.getClass(); type != null; type = type.getSuperclass()) {
            String name = type.getSimpleName();
            if ("VanillaCommandWrapper".equals(name) || "VanillaCommand".equals(name)) {
                return pluginOf(command) == null;
            }
        }
        return false;
    }

    private static List<String> vanillaNames(String word) {
        String name = withoutNamespace(word);
        for (List<String> names : VANILLA) {
            if (names.contains(name)) {
                return names;
            }
        }
        return Collections.emptyList();
    }

    private static String withoutNamespace(String name) {
        return name.substring(name.lastIndexOf(':') + 1).toLowerCase(Locale.ROOT);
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
