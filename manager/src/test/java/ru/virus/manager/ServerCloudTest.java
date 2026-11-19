package ru.virus.manager;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Скачивание файлов сервера: как GitHub — ответ API со ссылкой, потом перенаправление на хранилище. */
class ServerCloudTest {

    private HttpServer server;
    private final CopyOnWriteArrayList<String> storageAuth = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> apiAuth = new CopyOnWriteArrayList<>();
    private final byte[] payload = new byte[300_000];
    private String saved;

    @BeforeEach
    void start() throws Exception {
        saved = ServerCloud.api;
        new java.util.Random(1).nextBytes(payload);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var base = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/repos/ViRuS-MomentX/virus-app/releases/tags/server-files", exchange -> {
            apiAuth.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var body = ("{\"tag_name\":\"server-files\",\"assets\":[{\"name\":\"server.zip\",\"url\":\"" + base
                    + "/repos/ViRuS-MomentX/virus-app/releases/assets/7\"}]}").getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        // Как GitHub: ссылка API отвечает перенаправлением на хранилище
        server.createContext("/repos/ViRuS-MomentX/virus-app/releases/assets/7", exchange -> {
            apiAuth.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            exchange.getResponseHeaders().add("Location", base + "/storage/file?sig=abc");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/storage/file", exchange -> {
            storageAuth.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        ServerCloud.api = base;
    }

    @AfterEach
    void stop() {
        server.stop(0);
        ServerCloud.api = saved;
    }

    @Test
    void downloadsThroughTheRedirectAndKeepsTheTokenFromTheStorage(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve(AutoUpdate.TOKEN_FILE), "secret-token\n");
        var target = home.resolve("a/b/server.zip");

        assertEquals(target, ServerCloud.server(home, target));
        assertArrayEquals(payload, Files.readAllBytes(target));
        assertEquals("Bearer secret-token", apiAuth.getFirst());
        assertTrue(storageAuth.stream().allMatch(h -> h.equals("null")), "токен хранилищу не уходит: " + storageAuth);
    }

    @Test
    void saysWhatToDoWithoutAToken(@TempDir Path home) {
        server.removeContext("/repos/ViRuS-MomentX/virus-app/releases/tags/server-files");
        server.createContext("/repos/ViRuS-MomentX/virus-app/releases/tags/server-files", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        var e = assertThrows(java.io.IOException.class, () -> ServerCloud.server(home, home.resolve("server.zip")));
        assertTrue(e.getMessage().contains(AutoUpdate.TOKEN_FILE), e.getMessage());
        assertFalse(Files.exists(home.resolve("server.zip")));
    }
}
