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
    @DisplayName("an alias another plugin's command holds is not one of this command's names")
    void contestedAliasIsNotCounted() {
        register("essentials", "r", "reply");
        register("randomtp", "rtp", "r", "wild");

        assertEquals(Collections.singletonList("wild"), type("/rtp").otherLabels());
        assertEquals(Collections.singletonList("r"), type("/reply hi").otherLabels());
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
