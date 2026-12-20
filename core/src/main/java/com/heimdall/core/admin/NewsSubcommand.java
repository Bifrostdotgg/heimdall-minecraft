package com.heimdall.core.admin;

import com.heimdall.core.command.CommandSource;
import com.heimdall.core.feed.FeedService;
import com.heimdall.core.text.Msg;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.kyori.adventure.text.Component;

/**
 * {@code /hd news [dismiss <id>]}: the live announcements from the signed feed for this server, and
 * a way to stop a critical one repeating on join (departure D94).
 */
final class NewsSubcommand implements AdminSubcommand {

    @Override
    public String name() {
        return "news";
    }

    @Override
    public String usage() {
        return "[dismiss <id>]";
    }

    @Override
    public String description() {
        return "announcements from Bifrost for this server";
    }

    @Override
    public void run(final CommandSource source, final List<String> args, AdminContext context) {
        final FeedService news = context.news();
        if (news == null) {
            source.sendMessage(Msg.legacy("§eThis build has no announcement feed."));
            return;
        }
        if (args.isEmpty()) {
            context.async(new Runnable() {
                @Override
                public void run() {
                    for (Component line : news.newsLines()) {
                        source.sendMessage(line);
                    }
                }
            });
            return;
        }
        if (!"dismiss".equalsIgnoreCase(args.get(0)) || args.size() != 2) {
            source.sendMessage(Msg.legacy("§cUsage: /" + context.label() + " news [dismiss <id>]"));
            return;
        }
        if (!source.isPlayer() || source.uuid() == null) {
            source.sendMessage(Msg.legacy("§eDismissing is per admin; the console is told each "
                    + "announcement once already."));
            return;
        }
        final String id = args.get(1);
        context.async(new Runnable() {
            @Override
            public void run() {
                if (news.dismiss(source.uuid(), id)) {
                    source.sendMessage(Msg.legacy("§aDismissed. It will not be shown on join again."));
                } else {
                    source.sendMessage(Msg.legacy("§cNo live announcement has the id ")
                            .append(Msg.plain(id)).append(Msg.legacy("§c.")));
                }
            }
        });
    }

    @Override
    public List<String> complete(CommandSource source, List<String> args, AdminContext context) {
        if (args.size() == 1 && "dismiss".startsWith(args.get(0).toLowerCase(java.util.Locale.ROOT))) {
            return new ArrayList<String>(Collections.singletonList("dismiss"));
        }
        return new ArrayList<String>();
    }
}
