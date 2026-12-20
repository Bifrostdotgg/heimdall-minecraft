package com.heimdall.core.wiring;

import com.heimdall.core.admin.AdminCommand;
import com.heimdall.core.feed.Audience;
import com.heimdall.core.feed.FeedFetcher;
import com.heimdall.core.feed.FeedKeys;
import com.heimdall.core.feed.FeedService;
import com.heimdall.core.log.HeimdallLogger;
import com.heimdall.core.platform.PlayerHandle;
import com.heimdall.core.session.PlayerSessionListener;
import com.heimdall.core.update.FleetControls;
import com.heimdall.core.util.Registration;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;

/**
 * Assembles the announcement feed (departure D94) for one platform: the service, its poll, the
 * admin join notice, and the fleet switches handed to the automatic updater.
 *
 * <p>Called by each platform bootstrap before {@link UpdateWiring#install}, so the updater can be
 * given {@link Installed#controls()}.
 */
public final class FeedWiring {

    private FeedWiring() {
    }

    /**
     * @param platform the feed's name for this platform family: {@link Audience#BUKKIT},
     *     {@link Audience#VELOCITY} or {@link Audience#BUNGEE}
     */
    public static Installed install(
            final HeimdallLogger logger,
            final String currentVersion,
            final HeimdallRuntime runtime,
            final String platform) {
        final FeedService service = new FeedService(
                logger,
                runtime.platform().dataDirectory(),
                new FeedFetcher.Http(FeedFetcher.OFFICIAL_URL),
                FeedKeys.official(),
                new Supplier<Audience>() {
                    @Override
                    public Audience get() {
                        return new Audience(currentVersion, platform, runtime.platform().role());
                    }
                },
                () -> runtime.bootstrap().announcementsEnabled(),
                System::currentTimeMillis,
                new FeedService.Admins() {
                    @Override
                    public Collection<FeedService.Recipient> online() {
                        return onlineAdmins(logger, runtime);
                    }
                },
                new Supplier<String>() {
                    @Override
                    public String get() {
                        return runtime.commandLabel();
                    }
                },
                new SecureRandom());
        service.loadAtStart();
        final Registration poll = service.start(runtime.executors().scheduler(), runtime.executors().io());
        final Registration joins = runtime.playerSessions().onJoin(new PlayerSessionListener() {
            @Override
            public void onPlayerSession(PlayerHandle player, long timestampMs) {
                try {
                    if (!player.hasPermission(AdminCommand.PERMISSION)) {
                        return;
                    }
                    for (Component line : service.joinLines(player.uuid())) {
                        player.sendMessage(line);
                    }
                } catch (RuntimeException unavailable) {
                    logger.debug(() -> "could not tell " + player.name() + " the announcements: "
                            + unavailable);
                }
            }
        });
        return new Installed(service, Registration.once(new Runnable() {
            @Override
            public void run() {
                joins.close();
                poll.close();
            }
        }));
    }

    private static Collection<FeedService.Recipient> onlineAdmins(
            HeimdallLogger logger, HeimdallRuntime runtime) {
        List<FeedService.Recipient> out = new ArrayList<FeedService.Recipient>();
        Collection<PlayerHandle> online;
        try {
            online = runtime.platform().players().onlinePlayers();
        } catch (RuntimeException unavailable) {
            logger.debug(() -> "could not list online admins: " + unavailable);
            return out;
        }
        for (final PlayerHandle player : online) {
            try {
                if (!player.hasPermission(AdminCommand.PERMISSION)) {
                    continue;
                }
            } catch (RuntimeException gone) {
                continue;
            }
            final UUID uuid = player.uuid();
            out.add(new FeedService.Recipient() {
                @Override
                public UUID uuid() {
                    return uuid;
                }

                @Override
                public void send(Component line) {
                    player.sendMessage(line);
                }
            });
        }
        return out;
    }

    /** What {@link #install} produced. */
    public static final class Installed {

        private final FeedService service;
        private final Registration handle;

        private Installed(FeedService service, Registration handle) {
            this.service = service;
            this.handle = handle;
        }

        /** For {@code /hd news}. */
        public FeedService service() {
            return service;
        }

        /** The fleet switches, for {@link UpdateWiring#install}; read at each use. */
        public Supplier<FleetControls> controls() {
            return new Supplier<FleetControls>() {
                @Override
                public FleetControls get() {
                    return service.controls();
                }
            };
        }

        /** Stops the poll and the join notice. */
        public Registration handle() {
            return handle;
        }
    }
}
