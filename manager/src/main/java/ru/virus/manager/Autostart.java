package ru.virus.manager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * Автозапуск V.I.R.U.S. при входе в Windows.
 *
 * <p>Через папку «Автозагрузка», а не планировщик: туда может писать сам
 * пользователь, без прав администратора, и автозапуск включается одной
 * галочкой в панели. Кладём туда маленький скрипт, который запускает
 * V.I.R.U.S. без окна консоли.
 */
final class Autostart {

    private static final String FILE = "V.I.R.U.S.vbs";

    /** Задача старого скрипта tools/install-autostart.ps1. */
    static final String OLD_TASK = "VoiceBridgeBot";

    private final Path startupFolder;
    private final String javaw;
    private final Path jar;

    Autostart(Path startupFolder, String javaw, Path jar) {
        this.startupFolder = startupFolder;
        this.javaw = javaw;
        this.jar = jar;
    }

    /** Папка автозагрузки текущего пользователя; {@code null} — не Windows. */
    static Path windowsStartupFolder() {
        var appData = System.getenv("APPDATA");

        if (appData == null || !System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return null;
        }

        return Path.of(appData, "Microsoft", "Windows", "Start Menu", "Programs", "Startup");
    }

    boolean isSupported() {
        return startupFolder != null && jar != null;
    }

    /** Задача Планировщика: запуск при входе сразу от администратора, без вопроса Windows. */
    static final String TASK = "V.I.R.U.S.";

    /**
     * Последний известный ответ «включён ли автозапуск». Окно смотрит сюда
     * каждую секунду: спрашивать Планировщик (schtasks) так часто нельзя —
     * пока он медлит, окно не отвечает на нажатия.
     */
    private volatile boolean cached;

    boolean enabledCached() {
        return cached;
    }

    /** Спросить по-настоящему и запомнить. Не на потоке окна. */
    boolean refreshCached() {
        cached = isEnabled();
        return cached;
    }

    boolean isEnabled() {
        return isSupported() && (Files.isRegularFile(startupFolder.resolve(FILE)) || taskExists());
    }

    /** Скрипт для задачи лежит рядом с virus.jar. */
    private Path taskScript() {
        return jar.getParent().resolve("autostart.vbs");
    }

    void enable() throws IOException {
        if (!isSupported()) {
            throw new IOException("автозапуск умею ставить только на Windows и только из virus.jar");
        }

        // От администратора — через Планировщик с высшими правами: тогда и при входе Windows ничего не спросит
        if (SystemInfo.isWindows() && Admin.is()) {
            Files.writeString(taskScript(), script(), StandardCharsets.UTF_16LE);

            cached = true;

            if (run("schtasks", "/Create", "/F", "/TN", TASK, "/SC", "ONLOGON", "/RL", "HIGHEST", "/DELAY", "0000:15",
                    "/TR", "wscript.exe \"" + taskScript() + "\"") == 0) {
                Files.deleteIfExists(startupFolder.resolve(FILE));
                // Задача по умолчанию не стартует от батареи и снимается через 3 дня — убираем эти ограничения
                run("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                        "$s = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries "
                                + "-ExecutionTimeLimit ([TimeSpan]::Zero) -StartWhenAvailable -MultipleInstances IgnoreNew; "
                                + "Set-ScheduledTask -TaskName '" + TASK + "' -Settings $s | Out-Null");
                return;
            }
        }

        Files.createDirectories(startupFolder);
        Files.writeString(startupFolder.resolve(FILE), script(), StandardCharsets.UTF_16LE);
        cached = true;
    }

    /** Был обычный автозапуск, а теперь есть права — переставить на задачу с правами администратора. */
    void upgrade() {
        try {
            if (isSupported() && SystemInfo.isWindows() && Admin.is() && Files.isRegularFile(startupFolder.resolve(FILE)) && !taskExists()) {
                enable();
            }
        } catch (IOException ignored) {
            // останется как было
        }
    }

    /**
     * Автозапуск включён, но скрипт устарел: Java обновилась и лежит по новому
     * пути, V.I.R.U.S. переехал в другую папку, задача пропала — переписать.
     * Иначе при входе в Windows скрипт запускает несуществующий файл, и
     * V.I.R.U.S. просто не появляется.
     */
    void repair() {
        if (!isSupported()) {
            return;
        }

        try {
            var expected = script();
            var startup = startupFolder.resolve(FILE);

            if (Files.isRegularFile(startup)) {
                if (!expected.equals(Files.readString(startup, StandardCharsets.UTF_16LE))) {
                    Files.writeString(startup, expected, StandardCharsets.UTF_16LE);
                    Virus.say("Автозапуск: скрипт обновлён под текущие пути Java и V.I.R.U.S.");
                }

                return;
            }

            var task = taskScript();

            if (taskExists()) {
                if (!Files.isRegularFile(task) || !expected.equals(Files.readString(task, StandardCharsets.UTF_16LE))) {
                    Files.writeString(task, expected, StandardCharsets.UTF_16LE);
                    Virus.say("Автозапуск: скрипт задачи обновлён под текущие пути Java и V.I.R.U.S.");
                }
            } else if (Files.isRegularFile(task) && SystemInfo.isWindows() && Admin.is()) {
                // Скрипт есть, а задачи нет (её удалили чистильщиком или сбросом) — ставим заново
                enable();
                Virus.say("Автозапуск: задача Планировщика пропала — поставил заново.");
            }
        } catch (IOException e) {
            Virus.say("Автозапуск не проверился: " + e.getMessage());
        }
    }

    void disable() throws IOException {
        cached = false;

        if (startupFolder != null) {
            Files.deleteIfExists(startupFolder.resolve(FILE));
        }

        if (taskExists()) {
            run("schtasks", "/Delete", "/F", "/TN", TASK);
        }

        // Скрипт задачи — признак «автозапуск был включён», без него repair() не вернёт задачу
        if (jar != null && jar.getParent() != null) {
            Files.deleteIfExists(taskScript());
        }
    }

    private static boolean taskExists() {
        return SystemInfo.isWindows() && run("schtasks", "/Query", "/TN", TASK) == 0;
    }

    private static int run(String... command) {
        try {
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
            process.getInputStream().readAllBytes();
            return process.waitFor(15, TimeUnit.SECONDS) ? process.exitValue() : -1;
        } catch (IOException e) {
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    /**
     * Скрипт для Windows Script Host. Ноль во втором аргументе Run — без окна,
     * False — не ждать. Кавычки удвоены: так VBScript пишет кавычку внутри строки,
     * а без них путь с пробелами развалился бы на части.
     *
     * <p>Пишется в UTF-16 с меткой BOM: только так Windows Script Host читает
     * русские буквы в пути к папке.
     */
    String script() {
        // --background: при входе в Windows панель не открывается сама, только значок в трее.
        // Java нет по старому пути (обновилась) — берём javaw из PATH, чтобы автозапуск не умирал молча.
        return "\uFEFF' Запускает V.I.R.U.S. при входе в Windows. Удалить файл — убрать автозапуск.\r\n"
                + "Set shell = CreateObject(\"WScript.Shell\")\r\n"
                + "Set fso = CreateObject(\"Scripting.FileSystemObject\")\r\n"
                + "java = \"" + javaw + "\"\r\n"
                + "If Not fso.FileExists(java) Then java = \"javaw.exe\"\r\n"
                + "shell.CurrentDirectory = \"" + jar.getParent() + "\"\r\n"
                + "shell.Run \"\"\"\" & java & \"\"\" -jar \"\"" + jar + "\"\" --background\", 0, False\r\n";
    }

    /**
     * Стоит ли ещё задача старого скрипта автозапуска. Она запускает бота мимо
     * V.I.R.U.S., и тогда работали бы две копии с одним токеном.
     */
    static boolean oldTaskExists() {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return false;
        }

        try {
            var query = new ProcessBuilder("schtasks", "/Query", "/TN", OLD_TASK)
                    .redirectErrorStream(true)
                    .start();
            query.getInputStream().readAllBytes();

            return query.waitFor(10, TimeUnit.SECONDS) && query.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
