package ru.virus.manager;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.AWTException;
import java.awt.GraphicsEnvironment;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * V.I.R.U.S. — Versatile Instance Runner &amp; Unified Supervisor.
 *
 * <p>Окно, которое запускает ботов, следит, чтобы они работали, показывает их
 * консоль и правит их настройки. Закрытое окно прячется в трей — боты при этом
 * продолжают работать.
 */
public final class Virus {

    static final String NAME = "V.I.R.U.S.";

    private static TrayIcon trayIcon;

    private Virus() {
    }

    public static void main(String[] args) throws Exception {
        var background = Arrays.asList(args).contains("--background");

        if (GraphicsEnvironment.isHeadless()) {
            System.err.println(NAME + " — оконная программа, а экрана нет.");
            System.exit(1);
        }

        var home = home();
        VirusLog.start(home);
        SingleInstance acquired;

        try {
            acquired = SingleInstance.acquire(home, Virus::say);
        } catch (SingleInstance.Stuck stuck) {
            say(stuck.getMessage());
            JOptionPane.showMessageDialog(null, stuck.getMessage(), NAME, JOptionPane.WARNING_MESSAGE);
            return;
        }

        if (acquired == null) {
            // Уже работает и ответил — он сам покажет окно по нашей просьбе
            say("V.I.R.U.S. уже запущен — попросил его показать окно.");
            return;
        }

        // От администратора: служба zapret, OpenRGB с доступом к плате, закрытие программ, которые держат
        // экраны и подсветку. Windows спросит один раз; отказались — работаем как есть.
        var argList = Arrays.asList(args);

        if (SystemInfo.isWindows() && !argList.contains("--elevated") && !argList.contains("--no-admin")
                && System.getenv("VIRUS_NO_ADMIN") == null && ownJar() != null && !Admin.is()) {
            acquired.release();

            if (Admin.relaunch(Supervisor.findJavaw(), ownJar(), argList)) {
                say("Перезапускаюсь от администратора.");
                System.exit(0);
                return;
            }

            try {
                acquired = SingleInstance.acquire(home, Virus::say);
            } catch (SingleInstance.Stuck stuck) {
                JOptionPane.showMessageDialog(null, stuck.getMessage(), NAME, JOptionPane.WARNING_MESSAGE);
                return;
            }

            if (acquired == null) {
                return;
            }
        }

        var instance = acquired;

        say("Запуск: сборка " + AutoUpdate.current() + (background ? ", в фоне" : "") + (Admin.is() ? ", от администратора" : "") + ".");
        Theme.install();
        VirusLog.watchWindowThread(home);
        ChildGuard.start(home);
        ProcessJob.startInBackground();

        var supervisor = new Supervisor(home, Supervisor.findJava());
        var autostart = new Autostart(Autostart.windowsStartupFolder(), Supervisor.findJavaw(), ownJar());
        autostart.upgrade();
        // Путь к Java меняется с её обновлением — скрипт автозапуска переписываем под текущий
        autostart.repair();

        try {
            supervisor.load();
        } catch (Exception e) {
            JOptionPane.showMessageDialog(null, "Не прочитался processes.json: " + e.getMessage()
                    + "\nПоправь или удали его — тогда появятся процессы по умолчанию.", NAME, JOptionPane.ERROR_MESSAGE);
            System.exit(2);
            return;
        }

        // Бот лежит прямо в папке V.I.R.U.S. (первый запуск или распаковали
        // обновление поверх) — раскладываем по проекту, пока ничего не запущено
        String moveProblem = null;
        var projects = new Projects(home);

        if (projects.botInHome()) {
            try {
                var moved = projects.moveBot(supervisor);
                say("Файлы бота перенесены в projects/" + Projects.BOT + ": " + moved);
            } catch (Exception e) {
                moveProblem = e.getMessage();
            }
        }

        var moveWarning = moveProblem;

        // Задачи — до процессов: их запись быстрая, а выключение ПК ждать не станет
        var tasks = new TaskStore(home.resolve("tasks.json"));
        String tasksProblem = null;

        try {
            tasks.load();
        } catch (Exception e) {
            tasksProblem = e.getMessage();
        }

        var tasksWarning = tasksProblem;

        // «Играет в V.I.R.U.S.» в Discord — со своей картинкой
        var settings = new VirusSettings(home.resolve("virus-settings.json"));

        try {
            settings.load();
        } catch (Exception e) {
            say("virus-settings.json не прочитался: " + e.getMessage());
        }

        var startedAt = System.currentTimeMillis();
        var presenceStatus = new java.util.concurrent.atomic.AtomicReference<>("ещё не подключался");
        var presence = new DiscordPresence(
                () -> settings.flag("discord.enabled", true) ? settings.text("discord.app", "") : "",
                () -> new DiscordPresence.Activity(activityLine(supervisor), settings.text("discord.state", ""),
                        settings.text("discord.image", "virus"), "Versatile Instance Runner & Unified Supervisor",
                        startedAt),
                presenceStatus::set);
        presence.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                tasks.saveNow();
            } catch (Exception e) {
                say("Задачи не сохранились: " + e.getMessage());
            }

            presence.close();
            say("Выход: останавливаю процессы…");
            supervisor.stopAll();
            instance.release();
        }, "virus-shutdown"));

        Runnable quit = () -> System.exit(0);
        var hasTray = SystemTray.isSupported();

        SwingUtilities.invokeAndWait(() -> {
            // Конфиг ищется там, где живёт бот: после переезда — в папке его проекта
            var window = new MainWindow(supervisor,
                    new ConfigService(() -> supervisor.botFolder().resolve("config.properties")),
                    tasks, autostart, quit, hasTray);
            instance.onShow(() -> SwingUtilities.invokeLater(window::reveal));
            window.onDiscord(() -> PresenceDialog.show(window, settings, presence, presenceStatus::get,
                    window::toast));

            if (hasTray) {
                tray(window, quit);
            }

            window.refreshMissing();

            if (!background) {
                window.reveal();
            }

            DevicePage.applyOnStart(home);

            if (moveWarning != null) {
                JOptionPane.showMessageDialog(window, "Не получилось перенести бота в папку projects/"
                        + Projects.BOT + ": " + moveWarning + "\nПока он работает из папки V.I.R.U.S.",
                        NAME, JOptionPane.WARNING_MESSAGE);
            }

            if (tasksWarning != null) {
                JOptionPane.showMessageDialog(window, "Задачи не прочитались: " + tasksWarning
                        + "\nСтарый файл будет сохранён рядом как tasks.json.broken.", NAME, JOptionPane.WARNING_MESSAGE);
            }
        });

        // Значок в трее: при входе в Windows панель задач бывает ещё не готова — пробуем снова;
        // пропал (перезапустился Проводник) — ставим заново. Без значка спрятанное окно не найти.
        if (hasTray) {
            var trayStarted = System.currentTimeMillis();
            new javax.swing.Timer(5000, e -> {
                if (trayIcon == null || !Arrays.asList(SystemTray.getSystemTray().getTrayIcons()).contains(trayIcon)) {
                    var window = trayWindow;

                    if (window != null && retryTray(window, quit)) {
                        say("Значок в трее поставлен заново.");
                    } else if (background && System.currentTimeMillis() - trayStarted > 60_000 && window != null && !window.isVisible()) {
                        say("Значок в трее так и не встал — показываю окно.");
                        window.reveal();
                    }
                }
            }).start();
        } else if (background) {
            SwingUtilities.invokeLater(() -> {
                if (trayWindow != null) {
                    trayWindow.reveal();
                }
            });
        }

        supervisor.startAutostart();
    }

    private static volatile MainWindow trayWindow;

    /** Поставить значок ещё раз; true — получилось. */
    private static boolean retryTray(MainWindow window, Runnable quit) {
        try {
            if (trayIcon != null) {
                SystemTray.getSystemTray().remove(trayIcon);
            }

            trayIcon = null;
            tray(window, quit);
            return trayIcon != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** Первая строка статуса в Discord: сколько процессов работает. */
    static String activityLine(Supervisor supervisor) {
        var all = supervisor.all();
        var running = all.stream().filter(process -> process.state() == ManagedProcess.State.RUNNING).count();
        return running == 0 ? "Процессы остановлены" : "Работает процессов: " + running + " из " + all.size();
    }

    /** Папка V.I.R.U.S.: где лежит virus.jar, а рядом с ним — боты и их настройки. */
    static Path home() {
        var forced = System.getenv("VIRUS_HOME");

        if (forced != null && !forced.isBlank()) {
            return Path.of(forced).toAbsolutePath();
        }

        var jar = ownJar();
        return jar != null ? jar.getParent() : Path.of("").toAbsolutePath();
    }

    /** Путь к virus.jar; {@code null}, если запущены не из jar. */
    static Path ownJar() {
        try {
            var location = Path.of(Virus.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return Files.isRegularFile(location) ? location.toAbsolutePath() : null;
        } catch (URISyntaxException | SecurityException | NullPointerException e) {
            return null;
        }
    }

    /** Значок в трее: двойной клик — окно, правый — меню. */
    private static void tray(MainWindow window, Runnable quit) {
        trayWindow = window;
        var menu = new PopupMenu();
        var open = new MenuItem("Открыть V.I.R.U.S.");
        open.addActionListener(event -> SwingUtilities.invokeLater(window::reveal));
        var exit = new MenuItem("Выход (остановить всё)");
        exit.addActionListener(event -> new Thread(quit, "virus-quit").start());
        menu.add(open);

        if (DevicePage.LIGHTING) {
            menu.add(window.lightingMenu());
        }

        menu.addSeparator();
        menu.add(exit);

        var icon = new TrayIcon(AppIcon.image(64), NAME, menu);
        icon.setImageAutoSize(true);
        icon.addActionListener(event -> SwingUtilities.invokeLater(window::reveal));

        try {
            SystemTray.getSystemTray().add(icon);
            trayIcon = icon;
        } catch (AWTException e) {
            say("Значок в трее не встал: " + e.getMessage());
        }
    }

    /** Всплывающее уведомление у значка в трее. */
    static void notifyTray(String title, String text) {
        if (trayIcon != null) {
            trayIcon.displayMessage(title, text, TrayIcon.MessageType.INFO);
        }
    }

    static void say(String text) {
        System.out.println("[" + NAME + "] " + text);
    }
}
