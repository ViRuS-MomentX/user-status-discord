package ru.virus.manager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * Забота о сервере Minecraft, пока V.I.R.U.S. открыт: кто сейчас в игре (по
 * консоли), снимки мира прямо на ходу и по расписанию, свежий плагин с GitHub
 * перед каждым запуском.
 *
 * <p>Настройки — в папке сервера, файл {@value #SETTINGS}: переезжают вместе с ним.
 */
final class ServerCare {

    static final String SETTINGS = ".virus-care.json";

    /** Как часто можно снимать мир сам: 0 — не снимать. */
    static final List<Integer> BACKUP_HOURS = List.of(0, 3, 6, 12, 24);

    private static final Pattern JOINED = Pattern.compile("(?:INFO\\]|\\]:)\\s*:?\\s*([A-Za-z0-9_.]{1,16}) joined the game");
    private static final Pattern LEFT = Pattern.compile("(?:INFO\\]|\\]:)\\s*:?\\s*([A-Za-z0-9_.]{1,16}) left the game");
    private static final Pattern SAVED = Pattern.compile("Saved the game|Saved the world");

    private final ManagedProcess process;
    private final BiConsumer<String, Boolean> tell;
    private final Set<String> online = new LinkedHashSet<>();
    private final ScheduledExecutorService timer;
    private volatile CountDownLatch saved;
    private volatile boolean busy;

    /** @param tell что сказать человеку: текст и хорошо ли это */
    ServerCare(ManagedProcess process, BiConsumer<String, Boolean> tell) {
        this.process = process;
        this.tell = tell;
        this.timer = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "virus-" + process.spec().id() + "-care");
            thread.setDaemon(true);
            return thread;
        });
    }

    void start() {
        for (var line : process.log().since(0)) {
            read(line.text());
        }

        process.log().listen(line -> read(line.text()));
        process.beforeStart(this::beforeStart);
        timer.scheduleWithFixedDelay(this::autoBackup, 5, 5, TimeUnit.MINUTES);
    }

    // --- кто в игре -------------------------------------------------------------------

    private void read(String text) {
        synchronized (online) {
            if (text.contains("Starting minecraft server") || text.contains("Stopping server")
                    || text.contains("Запуск: ")) {
                online.clear();
            }

            var joined = JOINED.matcher(text);

            if (joined.find()) {
                online.add(joined.group(1));
            }

            var left = LEFT.matcher(text);

            if (left.find()) {
                online.remove(left.group(1));
            }
        }

        var latch = saved;

        if (latch != null && SAVED.matcher(text).find()) {
            latch.countDown();
        }
    }

    /** Игроки в игре сейчас; сервер не работает — никого. */
    List<String> online() {
        if (process.state() != ManagedProcess.State.RUNNING) {
            synchronized (online) {
                online.clear();
            }
            return List.of();
        }

        synchronized (online) {
            return List.copyOf(online);
        }
    }

    // --- настройки --------------------------------------------------------------------

    private Map<String, Object> settings() {
        var file = process.workdir().resolve(SETTINGS);

        try {
            if (Files.isRegularFile(file)) {
                return new LinkedHashMap<>(Json.object(Files.readString(file, StandardCharsets.UTF_8)));
            }
        } catch (IOException | RuntimeException ignored) {
            // кривой файл — как будто нет
        }

        return new LinkedHashMap<>();
    }

    private void save(String key, Object value) {
        var all = settings();
        all.put(key, value);

        try {
            var file = process.workdir().resolve(SETTINGS);
            Files.createDirectories(file.getParent());
            Files.writeString(file, Json.write(all), StandardCharsets.UTF_8);
        } catch (IOException e) {
            tell.accept("Настройка не сохранилась: " + e.getMessage(), false);
        }
    }

    int backupHours() {
        return settings().get("backupHours") instanceof Number n ? n.intValue() : 0;
    }

    void backupHours(int hours) {
        save("backupHours", hours);
    }

    boolean githubPlugin() {
        return Boolean.TRUE.equals(settings().get("githubPlugin"));
    }

    void githubPlugin(boolean on) {
        save("githubPlugin", on);
    }

    // --- снимки -----------------------------------------------------------------------

    boolean busy() {
        return busy;
    }

    /**
     * Снимок мира. Сервер работает — он не останавливается: запись мира на
     * время выключается (save-off), всё сохраняется (save-all flush), мир
     * складывается в архив, и запись включается снова.
     *
     * @param why латиницей, для имени файла: manual, auto
     * @return архив; null — миров нет
     */
    Path snapshot(String why) throws IOException {
        if (busy) {
            throw new IOException("снимок уже делается");
        }

        busy = true;
        var live = process.state() == ManagedProcess.State.RUNNING;

        try {
            if (live) {
                var latch = new CountDownLatch(1);
                saved = latch;
                process.send("save-off");
                process.send("save-all flush");

                try {
                    // Большой мир пишется долго; не дождались — снимаем всё равно, запись уже выключена
                    latch.await(90, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            return WorldSnapshots.take(process.workdir(), why);
        } finally {
            saved = null;

            if (live) {
                process.send("save-on");
            }

            busy = false;
        }
    }

    private void autoBackup() {
        try {
            var hours = backupHours();

            if (hours <= 0 || process.state() != ManagedProcess.State.RUNNING || busy) {
                return;
            }

            if (WorldSnapshots.recent(process.workdir(), hours * 3_600_000L)) {
                return;
            }

            var zip = snapshot("auto");

            if (zip != null) {
                tell.accept("Автоснимок мира: " + WorldSnapshots.title(zip) + ".", true);
            }
        } catch (IOException | RuntimeException e) {
            tell.accept("Автоснимок не сделан: " + e.getMessage(), false);
        }
    }

    // --- плагин с GitHub --------------------------------------------------------------

    /** Перед каждым запуском: включено «плагин с GitHub» — ставим свежую сборку, если она новее. */
    private void beforeStart() {
        if (!githubPlugin()) {
            return;
        }

        try {
            var result = updatePlugin();

            if (result != null) {
                tell.accept(result, true);
            }
        } catch (IOException e) {
            tell.accept("Плагин с GitHub не обновлён: " + e.getMessage() + ". Запускаю с тем, что есть.", false);
        }
    }

    /**
     * Скачать VirusSwords.jar последней сборки и поставить, если он не такой,
     * как стоящий. Сервер должен быть остановлен.
     *
     * @return что сделано; null — уже стоит та же сборка
     */
    String updatePlugin() throws IOException {
        var folder = process.workdir();
        var temp = folder.resolve(".virus-download").resolve(ServerCloud.PLUGIN_ASSET);
        ServerCloud.plugin(folder, temp);

        try {
            var current = folder.resolve("plugins").resolve(ServerCloud.PLUGIN_ASSET);

            if (Files.isRegularFile(current) && Files.mismatch(current, temp) == -1) {
                return null;
            }

            var removed = ServerTools.replacePlugin(folder, temp);
            return "Плагин обновлён с GitHub" + (removed.isEmpty() ? "" : " (убран " + String.join(", ", removed) + ")") + ".";
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    void stop() {
        timer.shutdownNow();
    }
}
