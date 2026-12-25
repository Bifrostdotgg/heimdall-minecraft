package com.heimdall.platform.bukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.pipeline.CommandAttempt;
import com.heimdall.core.pipeline.CommandPipeline;
import com.heimdall.core.pipeline.Verdict;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A typed command reaches the pipeline with every name the server runs it under. */
class BukkitCommandListenerTest {

    private final RecordingLogger logger = new RecordingLogger(true);
    private final Map<String, Command> known = new HashMap<String, Command>();
    private final List<CommandAttempt> seen = new ArrayList<CommandAttempt>();

    /** Registers as SimpleCommandMap does: the name and namespace win, an alias takes a free label. */
    private void register(String plugin, String name, String... aliases) {
        Command command = new Command(name, "", "", Arrays.asList(aliases)) {
            @Override
            public boolean execute(CommandSender sender, String label, String[] args) {
                return true;
            }
        };
        known.put(name, command);
        known.put(plugin + ":" + name, command);
        for (String alias : aliases) {
            known.putIfAbsent(alias, command);
            known.put(plugin + ":" + alias, command);
        }
    }

    private CommandAttempt type(BukkitCommandLabels labels, String line) {
        CommandPipeline pipeline = new CommandPipeline(logger);
        pipeline.register(attempt -> {
            seen.add(attempt);
            return Verdict.abstain();
        }, 0, "test");
        Player steve = mock(Player.class);
        when(steve.getUniqueId()).thenReturn(new UUID(1L, 2L));
        when(steve.getName()).thenReturn("Steve");
        new BukkitCommandListener(logger, pipeline,
                new BukkitMessenger(mock(Plugin.class), new RecordingLogger()), labels)
                .onCommand(new PlayerCommandPreprocessEvent(steve, line, new HashSet<Player>()));
        return seen.get(seen.size() - 1);
    }

    private CommandAttempt type(String line) {
        return type(new BukkitCommandLabels(known::get), line);
    }

    @Test
    @DisplayName("an alias carries the command's own name and its other aliases")
    void aliasCarriesTheCommandsNames() {
        register("essentials", "msg", "m", "pm", "tell");

        assertEquals(Arrays.asList("msg", "pm", "tell"), type("/m Alex hi").otherLabels());
        assertEquals(Arrays.asList("msg", "pm", "tell"), type("/Essentials:M Alex hi").otherLabels());
        assertEquals("/m Alex hi", type("/m Alex hi").raw());
    }

    @Test
    @DisplayName("the command map is asked only when something wants the other names, and once")
    void labelsAreLookedUpLazily() {
        List<String> asked = new ArrayList<String>();
        CommandAttempt attempt = type(new BukkitCommandLabels(label -> {
            asked.add(label);
            return null;
        }), "/msg Alex hi");
        assertTrue(asked.isEmpty(), asked.toString());

        assertEquals(Arrays.asList("tell", "w"), attempt.otherLabels());
        attempt.otherLabels();
        assertEquals(Collections.singletonList("msg"), asked);
    }

    @Test
    @DisplayName("an alias another plugin's command holds is not one of this command's names")
    void contestedAliasIsNotCounted() {
        register("essentials", "r", "reply");
        register("randomtp", "rtp", "r", "wild");

        assertEquals(Collections.singletonList("wild"), type("/rtp").otherLabels());
        assertEquals(Collections.singletonList("r"), type("/reply hi").otherLabels());
    }

    /** Named as the server's own class for a vanilla command, which is how one is recognised. */
    private static class VanillaCommandWrapper extends Command {

        VanillaCommandWrapper(String name, String... aliases) {
            super(name, "", "", Arrays.asList(aliases));
        }

        @Override
        public boolean execute(CommandSender sender, String label, String[] args) {
            return true;
        }
    }

    /** A plugin's command that the map wraps afresh per lookup, which only knows the word it was looked up by. */
    private static final class Wrapper extends VanillaCommandWrapper implements PluginIdentifiableCommand {

        private final Plugin plugin;

        Wrapper(Plugin plugin, String name, String... aliases) {
            super(name, aliases);
            this.plugin = plugin;
        }

        @Override
        public Plugin getPlugin() {
            return plugin;
        }
    }

    @Test
    @DisplayName("vanilla's messaging aliases go together where the map wraps each lookup")
    void vanillaAliasesFromFreshWrappers() {
        BukkitCommandLabels labels = new BukkitCommandLabels(label -> new VanillaCommandWrapper(label));

        assertEquals(Arrays.asList("msg", "w"), type(labels, "/tell Alex hi").otherLabels());
        assertEquals(Arrays.asList("tell", "w"), type(labels, "/minecraft:msg Alex hi").otherLabels());
        assertEquals(Collections.singletonList("teammsg"), type(labels, "/tm hi").otherLabels());
        assertTrue(type(labels, "/spawn").otherLabels().isEmpty());
        assertEquals(Collections.singletonList("tm"),
                type(new BukkitCommandLabels(label -> null), "/teammsg hi").otherLabels(),
                "with no command map a vanilla command cannot be looked up at all");
    }

    @Test
    @DisplayName("a plugin's plain command named like a vanilla alias is not the vanilla command")
    void rawPluginCommandIsNotVanilla() {
        register("warps", "w", "warp");
        register("towns", "tm");

        assertEquals(Collections.singletonList("warp"), type("/w home").otherLabels());
        assertTrue(type("/tm").otherLabels().isEmpty());
        assertEquals(Arrays.asList("msg", "tell"), type("/minecraft:w Alex hi").otherLabels(),
                "a label nothing is registered under can still be vanilla's");
        assertTrue(type(new BukkitCommandLabels(label -> new Wrapper(mock(Plugin.class), label)), "/w")
                .otherLabels().isEmpty(), "nor is a plugin's command in a vanilla wrapper");
    }

    @Test
    @DisplayName("a fresh wrapper per lookup is matched by name and declaring plugin")
    void freshWrappersAreMatchedByNameAndPlugin() {
        Plugin chat = mock(Plugin.class);
        Plugin town = mock(Plugin.class);
        BukkitCommandLabels labels = new BukkitCommandLabels(label -> {
            switch (label) {
                case "tm":
                case "townmap":
                    return new Wrapper(town, "townmap", "tm", "c", "t");
                case "c":
                    return new Wrapper(chat, "townmap");
                default:
                    return new Wrapper(chat, label);
            }
        });

        assertEquals(Collections.singletonList("townmap"), type(labels, "/tm").otherLabels(),
                "a plugin's own tm is not vanilla's, and c and t run something else");
        assertEquals(Collections.singletonList("tm"), type(labels, "/townmap").otherLabels());
    }

    @Test
    @DisplayName("another kind of command with the same name and no plugin is not the same command")
    void sameNameOfAnotherKindIsNotTheSame() {
        BukkitCommandLabels labels = new BukkitCommandLabels(label -> "r".equals(label)
                ? new Command("reply") {
                    @Override
                    public boolean execute(CommandSender sender, String used, String[] args) {
                        return true;
                    }
                }
                : new Wrapper(null, "reply", "r", "respond"));

        assertEquals(Collections.singletonList("respond"), type(labels, "/reply hi").otherLabels());
    }

    @Test
    @DisplayName("an unknown command, or a lookup that throws, still reaches the pipeline as typed")
    void unknownAndBroken() {
        assertTrue(type("/nothing here").otherLabels().isEmpty());

        CommandAttempt attempt = type(new BukkitCommandLabels(label -> {
            throw new NoSuchMethodError("getCommand");
        }), "/msg Alex hi");
        assertEquals("msg", attempt.label());
        assertTrue(attempt.otherLabels().isEmpty());
    }
}
