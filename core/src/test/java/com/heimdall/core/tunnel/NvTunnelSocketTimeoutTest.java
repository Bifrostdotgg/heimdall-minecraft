package com.heimdall.core.tunnel;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.heimdall.core.http.HmacSigner;
import com.heimdall.stubbot.StubBot;
import com.heimdall.stubbot.StubBotConfig;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The handshake read timeout, against the real library over loopback. */
class NvTunnelSocketTimeoutTest {

    private static final int HANDSHAKE_TIMEOUT_MS = 300;

    private final CountDownLatch opened = new CountDownLatch(1);
    private final CountDownLatch lost = new CountDownLatch(1);
    private final TunnelSocketListener listener = new TunnelSocketListener() {
        @Override
        public void onOpen() {
            opened.countDown();
        }

        @Override
        public void onText(String text) {
        }

        @Override
        public void onError(Throwable error) {
            lost.countDown();
        }

        @Override
        public void onClose(int code, String reason) {
            lost.countDown();
        }
    };

    private TunnelSocket socket(String url) {
        return new NvTunnelSocketFactory(2_000, HANDSHAKE_TIMEOUT_MS).create(url, listener);
    }

    @Test
    @DisplayName("a peer that accepts and never answers the upgrade is reported as an error")
    void aSilentPeerFailsTheAttempt() throws Exception {
        // Never accepted by hand: the kernel completes the TCP handshake from the backlog.
        try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            socket("ws://127.0.0.1:" + silent.getLocalPort() + "/tunnel").connect();

            assertTrue(lost.await(10, TimeUnit.SECONDS), "the attempt must not wait forever");
            assertFalse(opened.await(0, TimeUnit.SECONDS));
        }
    }

    @Test
    @DisplayName("once open, a connection may be quiet for longer than the handshake timeout")
    void theTimeoutIsLiftedOnceOpen() throws Exception {
        try (StubBot bot = StubBot.start(
                StubBotConfig.withDemoFixtures().bindHost("127.0.0.1").port(0))) {
            TunnelSettings settings = TunnelSettings.builder()
                    .endpoint(bot.baseUrl())
                    .guildId(StubBotConfig.DEFAULT_GUILD_ID)
                    .serverId("survival")
                    .apiKey(StubBotConfig.DEFAULT_API_KEY)
                    .build();
            TunnelSocket socket =
                    socket(TunnelUrls.upgradeUrl(settings, new HmacSigner(settings.apiKey())));
            socket.connect();
            assertTrue(opened.await(10, TimeUnit.SECONDS));

            assertFalse(lost.await(HANDSHAKE_TIMEOUT_MS * 5L, TimeUnit.MILLISECONDS),
                    "an idle open tunnel is the heartbeat's to judge");
            assertTrue(socket.isOpen());
            socket.abort();
        }
    }
}
