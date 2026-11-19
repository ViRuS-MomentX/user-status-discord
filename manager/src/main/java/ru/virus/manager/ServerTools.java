package ru.virus.manager;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Сервер Minecraft в папке проекта: найти его jar, пересоздать миры,
 * заменить плагин.
 */
final class ServerTools {

    /** Тестовый сервер — заводится в V.I.R.U.S. сам. */
    static final String ID = "test-server";

    /** Плагин, который разрабатывается: его прошлые сборки убираем при замене. */
    static final String PLUGIN = "virusswords";

    /** По этим словам в имени узнаём jar самого сервера, а не библиотеки рядом. */
    private static final List<String> SERVER_JARS = List.of(
            "paper", "purpur", "folia", "pufferfish", "spigot", "craftbukkit", "fabric", "forge",
            "neoforge", "quilt", "server", "minecraft");

    /** Где V.I.R.U.S. помнит, какой плагин ставил последним. */
    private static final String LAST_PLUGIN = ".virus-plugin";

    private ServerTools() {
    }

    static ProcessSpec defaultSpec() {
        return new ProcessSpec(ID, "Тестовый сервер",
                List.of("{java}", "-Xms2G", "-Xmx4G", "-jar", "{jar}", "nogui"),
                "projects/" + ID, false, true, true);
    }

    /** Сервер ли это: по «nogui» в команде или по {jar}. */
    static boolean isServer(ProcessSpec spec) {
        return spec.command().stream().anyMatch(part -> part.equalsIgnoreCase("nogui") || part.contains("{jar}"));
    }

    /** jar сервера в папке: единственный — он; несколько — по названию. */
    static Path serverJar(Path folder) {
        List<Path> jars;

        try (var stream = Files.list(folder)) {
            jars = stream.filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return null;
        }

        if (jars.size() == 1) {
            return jars.getFirst();
        }

        for (var word : SERVER_JARS) {
            for (var jar : jars) {
                if (jar.getFileName().toString().toLowerCase(Locale.ROOT).contains(word)) {
                    return jar;
                }
            }
        }

        return jars.isEmpty() ? null : jars.getFirst();
    }

    /**
     * Где на самом деле лежит сервер: сама папка или единственная подпапка с
     * server.properties и jar — когда скопировали папку сервера целиком.
     */
    static Path serverHome(Path folder) {
        if (serverJar(folder) != null || !Files.isDirectory(folder)) {
            return folder;
        }

        try (var stream = Files.list(folder)) {
            var inner = stream.filter(Files::isDirectory)
                    .filter(sub -> Files.isRegularFile(sub.resolve("server.properties")) && serverJar(sub) != null)
                    .toList();
            return inner.size() == 1 ? inner.getFirst() : folder;
        } catch (IOException e) {
            return folder;
        }
    }

    /** Имя мира из server.properties; нет файла — «world». */
    static String levelName(Path folder) {
        var file = folder.resolve("server.properties");

        if (Files.isRegularFile(file)) {
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                var props = new Properties();
                props.load(reader);
                var name = props.getProperty("level-name", "world").strip();
                return name.isEmpty() ? "world" : name;
            } catch (IOException | IllegalArgumentException ignored) {
                // кривой файл — берём обычное имя
            }
        }

        return "world";
    }

    /**
     * Папки всех трёх измерений. У Paper и Spigot они рядом: world,
     * world_nether, world_the_end; у ванильного сервера ад и край лежат внутри
     * world — их убирает удаление самой world.
     */
    static List<Path> worlds(Path folder) {
        var level = levelName(folder);
        var result = new ArrayList<Path>();

        for (var name : List.of(level, level + "_nether", level + "_the_end")) {
            var path = folder.resolve(name).normalize();

            // Имя мира с «..» не уведёт за пределы папки сервера
            if (path.startsWith(folder.normalize()) && Files.isDirectory(path)) {
                result.add(path);
            }
        }

        return result;
    }

    /** Удаляет миры — при следующем запуске сервер создаст новые. @return сколько удалено */
    static int deleteWorlds(Path folder) throws IOException {
        var worlds = worlds(folder);

        for (var world : worlds) {
            deleteTree(world);
        }

        return worlds.size();
    }

    /**
     * Ставит выбранный jar вместо прошлой сборки плагина: убирает все
     * VirusSwords-*.jar и тот jar, что V.I.R.U.S. ставил в прошлый раз.
     * Папку с настройками плагина не трогает.
     *
     * @return какие файлы убраны
     */
    static List<String> replacePlugin(Path folder, Path chosen) throws IOException {
        var plugins = folder.resolve("plugins");
        Files.createDirectories(plugins);

        var memo = folder.resolve(LAST_PLUGIN);
        var last = Files.isRegularFile(memo) ? Files.readString(memo, StandardCharsets.UTF_8).strip() : "";
        var removed = new ArrayList<String>();

        try (var stream = Files.list(plugins)) {
            for (var jar : stream.filter(Files::isRegularFile).toList()) {
                var name = jar.getFileName().toString();
                var lower = name.toLowerCase(Locale.ROOT);

                if (lower.endsWith(".jar") && (lower.startsWith(PLUGIN) || name.equals(last))
                        && !jar.equals(plugins.resolve(chosen.getFileName().toString()))) {
                    Files.delete(jar);
                    // Paper держит переделанную копию плагина у себя в кэше — её тоже прочь,
                    // иначе при совпадении имени мог бы подняться старый код
                    Files.deleteIfExists(plugins.resolve(".paper-remapped").resolve(name));
                    removed.add(name);
                }
            }
        }

        Files.copy(chosen, plugins.resolve(chosen.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(memo, chosen.getFileName().toString(), StandardCharsets.UTF_8);
        // Поставили руками — автообновление не должно ставить ту же сборку ещё раз
        Files.writeString(folder.resolve(PluginWatch.DEPLOYED), PluginWatch.signature(chosen), StandardCharsets.UTF_8);
        return removed;
    }

    // --- установка из облака -----------------------------------------------------------

    /** Отметка: сервер поставлен кнопкой «Установить сервер» — дата и что поставлено. */
    static final String INSTALLED = ".virus-server";

    static boolean installed(Path folder) {
        return Files.isRegularFile(folder.resolve(INSTALLED));
    }

    /**
     * Ставит сервер из архива в папку: прежние jar сервера убираются (чтобы
     * {jar} не выбрал старый), файлы из архива кладутся поверх. Плагины и их
     * настройки, server.properties и прочее, чего в архиве нет, остаются.
     *
     * @param wipeWorlds удалить нынешний мир — без снимка: это тестовый мир
     * @return сколько файлов поставлено
     */
    static int install(Path folder, Path zip, boolean wipeWorlds) throws IOException {
        Files.createDirectories(folder);

        if (wipeWorlds) {
            deleteWorlds(folder);
        }

        // Старый jar сервера рядом с новым — {jar} мог бы взять его
        try (var stream = Files.list(folder)) {
            for (var jar : stream.filter(Files::isRegularFile).toList()) {
                var lower = jar.getFileName().toString().toLowerCase(Locale.ROOT);

                if (lower.endsWith(".jar") && SERVER_JARS.stream().anyMatch(lower::contains)) {
                    Files.delete(jar);
                }
            }
        }

        var root = folder.toAbsolutePath().normalize();
        var count = 0;

        try (var in = new java.util.zip.ZipInputStream(Files.newInputStream(zip))) {
            java.util.zip.ZipEntry entry;

            while ((entry = in.getNextEntry()) != null) {
                var target = root.resolve(entry.getName()).normalize();

                // Архив не пишет за пределы папки сервера; токены сюда не приезжают
                if (!target.startsWith(root) || entry.isDirectory()
                        || target.getFileName().toString().toLowerCase(Locale.ROOT).contains("token")) {
                    continue;
                }

                Files.createDirectories(target.getParent());
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                count++;
            }
        }

        Files.writeString(folder.resolve(INSTALLED), java.time.LocalDateTime.now().withNano(0) + " " + count
                + " файлов из " + ServerCloud.SERVER_TAG + "\n", StandardCharsets.UTF_8);
        return count;
    }

    // --- память и команда ---------------------------------------------------------------

    /** Флаги сборщика мусора, которые советуют для Paper (Aikar) — те же, что в minecraft.service. */
    static final List<String> GC_FLAGS = List.of(
            "-XX:+UseG1GC", "-XX:+ParallelRefProcEnabled", "-XX:MaxGCPauseMillis=200",
            "-XX:+UnlockExperimentalVMOptions", "-XX:+DisableExplicitGC", "-XX:+AlwaysPreTouch",
            "-XX:G1NewSizePercent=30", "-XX:G1MaxNewSizePercent=40", "-XX:G1HeapRegionSize=8M",
            "-XX:G1ReservePercent=20", "-XX:G1HeapWastePercent=5", "-XX:G1MixedGCCountTarget=4",
            "-XX:InitiatingHeapOccupancyPercent=15", "-XX:G1MixedGCLiveThresholdPercent=90",
            "-XX:G1RSetUpdatingPauseTimePercent=5", "-XX:SurvivorRatio=32", "-XX:+PerfDisableSharedMem",
            "-XX:MaxTenuringThreshold=1");

    /** Сколько гигабайт отдано серверу (по -Xmx); не понять — 0. */
    static int memory(ProcessSpec spec) {
        for (var part : spec.command()) {
            var m = java.util.regex.Pattern.compile("(?i)-Xmx(\\d+)([gm])").matcher(part);

            if (m.matches()) {
                var n = Integer.parseInt(m.group(1));
                return m.group(2).equalsIgnoreCase("g") ? n : Math.max(1, n / 1024);
            }
        }

        return 0;
    }

    /** Та же команда с другой памятью: -Xms и -Xmx заменяются, остальное как было. */
    static ProcessSpec withMemory(ProcessSpec spec, int gb) {
        var command = new ArrayList<String>();
        var set = false;

        for (var part : spec.command()) {
            if (part.matches("(?i)-Xm[sx]\\d+[gmk]?")) {
                if (!set) {
                    command.add("-Xms" + gb + "G");
                    command.add("-Xmx" + gb + "G");
                    set = true;
                }
                continue;
            }

            command.add(part);
        }

        if (!set) {
            command.addAll(1, List.of("-Xms" + gb + "G", "-Xmx" + gb + "G"));
        }

        return new ProcessSpec(spec.id(), spec.name(), command, spec.workdir(), spec.autostart(), spec.restart(),
                spec.supervised());
    }

    /** Команда как у сервера на Linux: память, флаги Aikar, jar, без окна. */
    static List<String> tunedCommand(int gb) {
        var command = new ArrayList<String>();
        command.add("{java}");
        command.add("-Xms" + gb + "G");
        command.add("-Xmx" + gb + "G");
        command.addAll(GC_FLAGS);
        command.addAll(List.of("-jar", "{jar}", "nogui"));
        return command;
    }

    // --- server.properties --------------------------------------------------------------

    /** Свойства сервера; нет файла — пусто (сервер создаст его при первом запуске). */
    static java.util.Map<String, String> properties(Path folder) {
        var result = new java.util.LinkedHashMap<String, String>();
        var file = folder.resolve("server.properties");

        if (!Files.isRegularFile(file)) {
            return result;
        }

        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            var props = new Properties();
            props.load(reader);

            for (var name : props.stringPropertyNames()) {
                result.put(name, props.getProperty(name));
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // кривой файл — как будто нет
        }

        return result;
    }

    /**
     * Меняет свойства на месте: строка «ключ=…» переписывается, комментарии и
     * порядок остаются; чего не было — дописывается в конец.
     */
    static void setProperties(Path folder, java.util.Map<String, String> changes) throws IOException {
        var file = folder.resolve("server.properties");
        var lines = Files.isRegularFile(file)
                ? new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8)) : new ArrayList<String>();
        var left = new java.util.LinkedHashMap<>(changes);

        for (var i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            var eq = line.indexOf('=');

            if (line.startsWith("#") || eq < 0) {
                continue;
            }

            var key = line.substring(0, eq).strip();

            if (left.containsKey(key)) {
                lines.set(i, key + "=" + escape(left.remove(key)));
            }
        }

        for (var entry : left.entrySet()) {
            lines.add(entry.getKey() + "=" + escape(entry.getValue()));
        }

        var temp = file.resolveSibling("server.properties.tmp");
        Files.write(temp, lines, StandardCharsets.UTF_8);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Как Properties пишет значение: не-ASCII — юникод-кодами, чтобы сервер прочёл его в любой кодировке. */
    static String escape(String value) {
        var out = new StringBuilder();

        for (var c : value.toCharArray()) {
            if (c == '\\') {
                out.append("\\\\");
            } else if (c < 0x20 || c > 0x7E) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }

        return out.toString();
    }

    /** Сколько места занимает мир (все измерения), в байтах. */
    static long worldSize(Path folder) {
        var total = 0L;

        for (var world : worlds(folder)) {
            try (var walk = Files.walk(world)) {
                total += walk.filter(Files::isRegularFile).mapToLong(path -> {
                    try {
                        return Files.size(path);
                    } catch (IOException e) {
                        return 0;
                    }
                }).sum();
            } catch (IOException ignored) {
                // мир меняется на ходу — сколько успели посчитать
            }
        }

        return total;
    }

    private static void deleteTree(Path path) throws IOException {
        try (var walk = Files.walk(path)) {
            for (var item : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(item);
            }
        }
    }
}
