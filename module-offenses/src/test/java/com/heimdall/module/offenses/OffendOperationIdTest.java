package com.heimdall.module.offenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.heimdall.core.concurrent.HeimdallExecutors;
import com.heimdall.core.config.ServerRole;
import com.heimdall.core.http.ApiClient;
import com.heimdall.core.http.ApiSettings;
import com.heimdall.core.http.HeimdallApi;
import com.heimdall.core.json.Payload;
import com.heimdall.core.log.RecordingLogger;
import com.heimdall.core.testing.FakeCommandSource;
import com.heimdall.core.testing.FakePlatform;
import com.heimdall.core.testing.FakePlayer;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One {@code /offend} is one operation to the bot, however many requests it takes to deliver. */
class OffendOperationIdTest {

    @Test
    @DisplayName("a retry repeats the command's id, and a second command gets its own")
    void oneIdPerCommand(@TempDir Path dir) throws Exception {
        final List<String> ids = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            ids.add(Payload.parse(read(exchange.getRequestBody())).string("opId", ""));
            // The first answer is lost, so the client asks again.
            byte[] answer = (ids.size() == 1 ? "{}"
                    : "{\"success\":true,\"data\":{\"command\":\"\",\"action\":\"warn\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(ids.size() == 1 ? 503 : 200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        RecordingLogger logger = new RecordingLogger(true);
        HeimdallExecutors executors = new HeimdallExecutors(logger, 2);
        try {
            FakePlatform platform = new FakePlatform(ServerRole.STANDALONE, dir);
            platform.join(FakePlayer.named("Steve"));
            ApiClient client = new ApiClient(logger, ApiSettings.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .guildId("123456789012345678")
                    .apiKey("test-secret-key")
                    .serverId("survival")
                    .retries(3)
                    .retryDelayMs(5)
                    .build(), executors.io());
            HeimdallApi api = new HeimdallApi(client);
            OffendCommand command = new OffendCommand(logger, api,
                    new OffenseTypeCache(logger, api), platform.players(), platform.console());
            FakeCommandSource staff = FakeCommandSource.player("ModMandy");

            command.execute(staff, Arrays.asList("Steve", "xray"));
            awaitSize(ids, 2);
            command.execute(staff, Arrays.asList("Steve", "xray"));
            awaitSize(ids, 3);

            assertFalse(ids.get(0).isEmpty());
            assertEquals(ids.get(0), ids.get(1));
            assertNotEquals(ids.get(0), ids.get(2));
        } finally {
            executors.shutdown(2000);
            server.stop(0);
        }
    }

    private static void awaitSize(List<String> ids, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000L;
        while (ids.size() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertEquals(expected, ids.size());
    }

    private static String read(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        for (int n = in.read(chunk); n >= 0; n = in.read(chunk)) {
            out.write(chunk, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
