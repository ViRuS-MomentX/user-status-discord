package ru.virus.manager;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Файлы сервера с GitHub: сам сервер — архив server.zip из пре-релиза
 * server-files в репозитории V.I.R.U.S. (по тому же токену, что и обновления),
 * и свежая сборка плагина VirusSwords — из его релиза latest (по токену из
 * github-token.txt в папке сервера, как у start.bat).
 *
 * <p>Токен уходит только GitHub: по ссылке на хранилище файлов, куда GitHub
 * перенаправляет, он не передаётся.
 */
final class ServerCloud {

    /** Пре-релиз с сервером: /releases/latest его не видит, автообновлению он не мешает. */
    static final String SERVER_TAG = "server-files";
    static final String SERVER_ASSET = "server.zip";

    static final String PLUGIN_REPO = "ViRuS-MomentX/VirusSwords";
    static final String PLUGIN_TAG = "latest";
    static final String PLUGIN_ASSET = "VirusSwords.jar";
    /** Токен с доступом к релизам плагина — в папке сервера, тот же файл, что читает start.bat. */
    static final String PLUGIN_TOKEN = "github-token.txt";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /** Адрес API GitHub; в тестах подменяется на свой сервер. */
    static String api = "https://api.github.com";

    private ServerCloud() {
    }

    /** server.zip в target. Токен — update-token.txt рядом с virus.jar. */
    static Path server(Path virusHome, Path target) throws IOException {
        var token = AutoUpdate.readToken(virusHome);
        var url = asset(AutoUpdate.REPO, SERVER_TAG, SERVER_ASSET, token,
                "положи токен обновлений в " + AutoUpdate.TOKEN_FILE + " рядом с virus.jar");
        return download(url, token, target);
    }

    /** Есть ли чем качать плагин. */
    static boolean hasPluginToken(Path server) {
        return !pluginToken(server).isBlank();
    }

    /** VirusSwords.jar последней сборки в target. */
    static Path plugin(Path server, Path target) throws IOException {
        var token = pluginToken(server);
        var url = asset(PLUGIN_REPO, PLUGIN_TAG, PLUGIN_ASSET, token,
                "положи токен с доступом к " + PLUGIN_REPO + " в " + PLUGIN_TOKEN + " в папке сервера");
        return download(url, token, target);
    }

    private static String pluginToken(Path server) {
        try {
            var file = server.resolve(PLUGIN_TOKEN);

            if (Files.isRegularFile(file)) {
                return Files.readString(file, StandardCharsets.UTF_8).strip();
            }
        } catch (IOException ignored) {
            // нет файла — нет токена
        }

        return "";
    }

    /** Ссылка API на файл релиза: только она отдаёт файл приватного репозитория по токену. */
    private static String asset(String repo, String tag, String name, String token, String howToFix) throws IOException {
        var request = HttpRequest.newBuilder(URI.create(api + "/repos/" + repo + "/releases/tags/" + tag))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", Virus.NAME);

        if (!token.isBlank()) {
            request.header("Authorization", "Bearer " + token);
        }

        HttpResponse<String> response;

        try {
            response = HTTP.send(request.GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("прервано");
        }

        var code = response.statusCode();

        if (code == 401 || code == 403 || code == 404 && token.isBlank()) {
            throw new IOException(token.isBlank() ? "репозиторий приватный — " + howToFix
                    : "GitHub не принял токен (" + code + ") — " + howToFix);
        }

        if (code == 404) {
            throw new IOException("на GitHub нет релиза " + tag + " в " + repo);
        }

        if (code != 200) {
            throw new IOException("GitHub ответил " + code);
        }

        return find(Json.object(response.body()), name);
    }

    static String find(Map<String, Object> release, String name) throws IOException {
        if (release.get("assets") instanceof List<?> assets) {
            for (var item : assets) {
                if (item instanceof Map<?, ?> asset && name.equals(asset.get("name")) && asset.get("url") != null) {
                    return String.valueOf(asset.get("url"));
                }
            }
        }

        throw new IOException("в релизе нет файла " + name);
    }

    private static Path download(String url, String token, Path target) throws IOException {
        Files.createDirectories(target.toAbsolutePath().getParent());
        var first = true;

        try {
            for (var hop = 0; hop < 5; hop++) {
                var request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofMinutes(10))
                        .header("User-Agent", Virus.NAME)
                        .header("Accept", "application/octet-stream");

                if (first && !token.isBlank()) {
                    request.header("Authorization", "Bearer " + token);
                }

                var response = HTTP.send(request.GET().build(), HttpResponse.BodyHandlers.ofFile(target));
                var code = response.statusCode();

                if (code == 200) {
                    return target;
                }

                var location = response.headers().firstValue("Location");

                if (code >= 300 && code < 400 && location.isPresent()) {
                    url = URI.create(url).resolve(location.get()).toString();
                    first = false;
                    continue;
                }

                Files.deleteIfExists(target);
                throw new IOException("файл не скачался: GitHub ответил " + code);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Files.deleteIfExists(target);
            throw new IOException("прервано");
        }

        Files.deleteIfExists(target);
        throw new IOException("файл не скачался: слишком много перенаправлений");
    }
}
