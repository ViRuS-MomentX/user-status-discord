package ru.virus.manager;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ImageIcon;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JLayeredPane;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.font.TextAttribute;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Окно V.I.R.U.S.
 */
final class MainWindow extends JFrame {

    private final Supervisor supervisor;
    private final ConfigService config;
    private final Autostart autostart;
    private final Runnable quit;
    private final boolean tray;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        var thread = new Thread(runnable, "virus-ui-worker");
        thread.setDaemon(true);
        return thread;
    });

    private final MatrixBackground background = new MatrixBackground();
    private final JPanel processList = Ui.transparent(null);
    private final Map<String, ProcessRow> rows = new LinkedHashMap<>();
    private final TaskStore tasksStore;
    private final ProcessPage processPage;
    private final HomePage homePage;
    private final NavRow homeRow;
    private final ConfigPage configPage;
    private final TasksPage tasksPage;
    private final NavRow tasksRow;
    private final RepliesPage repliesPage;
    private final NavRow repliesRow;
    /** Автообновление плагина — у каждого сервера Minecraft своё. */
    private final Map<String, PluginWatch> watches = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, ServerCare> cares = new java.util.concurrent.ConcurrentHashMap<>();
    /** Доктор у каждого процесса: узнаёт поломки по консоли. */
    private final Map<String, Doctor> doctors = new java.util.concurrent.ConcurrentHashMap<>();
    /** Прошлое состояние процессов — чтобы заметить падение. */
    private final Map<String, ManagedProcess.State> lastStates = new java.util.HashMap<>();
    private final DevicePage devicePage;
    private final Ui.Card side;
    private final java.util.prefs.Preferences prefs = java.util.prefs.Preferences.userNodeForPackage(MainWindow.class);

    private final NavRow deviceRow;
    private final CardLayout pages = new CardLayout();
    private final JPanel center = Ui.transparent(pages);
    private final NavRow configRow;
    private final Ui.Switch autostartSwitch;
    private final JPanel banners = Ui.transparent(null);
    private final JLabel toast = new JLabel();
    private final Timer toastTimer;

    private String view = "";
    private Runnable onDiscord = () -> toast("Статус в Discord недоступен");
    private boolean trayHintShown;

    MainWindow(Supervisor supervisor, ConfigService config, TaskStore tasks, Autostart autostart,
               Runnable quit, boolean tray) {
        super(Virus.NAME);
        this.supervisor = supervisor;
        this.autoUpdate = new AutoUpdate(AutoUpdate.LATEST, () -> AutoUpdate.readToken(supervisor.home()));
        this.tasksStore = tasks;
        this.config = config;
        this.autostart = autostart;
        this.quit = quit;
        this.tray = tray;

        setIconImages(List.of(AppIcon.image(16), AppIcon.image(32), AppIcon.image(48), AppIcon.image(256)));
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        setMinimumSize(new Dimension(980, 640));
        setSize(1320, 860);
        setLocationRelativeTo(null);

        processPage = new ProcessPage(background, worker, this::editProcess);
        processPage.watches(this::watch);
        processPage.servers(this::care, spec -> {
            supervisor.put(spec);
            refresh();
        }, supervisor.home());
        processPage.doctors(this::doctor, this::cure);
        configPage = new ConfigPage(background, config, this::toast, this::configSaved);
        devicePage = new DevicePage(background, supervisor.home(), this::toast, this::bridgeApi);
        tasksPage = new TasksPage(background, tasks, this::toast, this::projectNames);
        repliesPage = new RepliesPage(background, supervisor::botFolder, this::toast);

        // Фон — всё окно; поверх него карточки с отступами, чтобы между ними
        // оставалось место для кода и волн
        background.setLayout(new BorderLayout(0, 14));
        background.setBorder(BorderFactory.createEmptyBorder(14, 18, 18, 18));
        setContentPane(background);

        // Шапка
        var logo = new JLabel(new ImageIcon(AppIcon.image(40)));
        var name = Ui.label(Virus.NAME, Theme.mono.deriveFont(Font.BOLD, 21f)
                .deriveFont(Map.of(TextAttribute.TRACKING, 0.2f)), Theme.ACCENT);
        var sub = Ui.muted("Versatile Instance Runner & Unified Supervisor", 12.5f);
        var titles = Ui.transparent(new BorderLayout(0, 2));
        titles.add(name, BorderLayout.NORTH);
        titles.add(sub, BorderLayout.CENTER);
        var brand = Ui.transparent(new FlowLayout(FlowLayout.LEFT, 12, 0));
        var menu = Ui.ghost("");
        menu.setIcon(new Icons(Icons.Kind.MENU, Theme.MUTED, 18));
        menu.setToolTipText("Скрыть или показать меню слева");
        menu.addActionListener(e -> toggleSide());
        brand.add(menu);
        brand.add(logo);
        brand.add(titles);

        autostartSwitch = new Ui.Switch(false);
        autostartSwitch.setToolTipText("Запускать V.I.R.U.S. при входе в Windows");
        autostartSwitch.onChange(this::setAutostart);
        var autostartLabel = Ui.muted("Автозапуск", 13.5f);
        var report = Ui.button("Отчёт для разбора");
        report.setIcon(Icons.of(Icons.Kind.REPORT, Theme.TEXT));
        report.setIconTextGap(8);
        report.setToolTipText("Собрать логи и настройки без токенов в один архив — его можно отправить");
        report.addActionListener(e -> makeReport());

        var discord = Ui.button("Discord");
        discord.setIcon(Icons.of(Icons.Kind.GEAR, Theme.TEXT));
        discord.setIconTextGap(8);
        discord.setToolTipText("Статус «Играет в V.I.R.U.S.» с картинкой в профиле Discord");
        discord.addActionListener(e -> onDiscord.run());

        var quitButton = Ui.danger("Выключить всё");
        quitButton.setIcon(Icons.of(Icons.Kind.POWER, Theme.ERROR));
        quitButton.setIconTextGap(8);
        quitButton.setToolTipText("Остановить все процессы и закрыть V.I.R.U.S.");
        quitButton.addActionListener(e -> confirmQuit());

        var actions = Ui.transparent(new FlowLayout(FlowLayout.RIGHT, 10, 0));

        if (autostart.isSupported()) {
            actions.add(autostartSwitch);
            actions.add(autostartLabel);
            actions.add(Box.createHorizontalStrut(10));
        }

        var update = Ui.button("Обновить");
        update.setIcon(Icons.of(Icons.Kind.UP, Theme.ACCENT));
        update.setIconTextGap(8);
        update.setToolTipText("Выбрать присланный архив V.I.R.U.S.zip — V.I.R.U.S. обновится и перезапустится сам");
        update.addActionListener(e -> updateNow());

        actions.add(update);
        actions.add(discord);
        actions.add(report);
        actions.add(quitButton);

        var header = Ui.transparent(new BorderLayout());
        header.add(brand, BorderLayout.WEST);
        header.add(actions, BorderLayout.EAST);

        banners.setLayout(new BoxLayout(banners, BoxLayout.Y_AXIS));
        var top = Ui.transparent(new BorderLayout(0, 10));
        top.add(header, BorderLayout.NORTH);
        top.add(banners, BorderLayout.CENTER);

        // Боковая панель
        side = new Ui.Card(null);
        side.setLayout(new BoxLayout(side, BoxLayout.Y_AXIS));
        side.setBorder(BorderFactory.createEmptyBorder(16, 12, 16, 12));
        side.setPreferredSize(new Dimension(280, 10));
        Ui.rippleThrough(side, background);

        processList.setLayout(new BoxLayout(processList, BoxLayout.Y_AXIS));
        processList.setAlignmentX(LEFT_ALIGNMENT);

        var add = Ui.ghost("Добавить процесс");
        add.setIcon(Icons.of(Icons.Kind.PLUS, Theme.MUTED));
        add.setIconTextGap(10);
        add.setHorizontalAlignment(JLabel.LEFT);
        add.setAlignmentX(LEFT_ALIGNMENT);
        add.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        add.addActionListener(e -> editProcess(null));

        var duplicates = Ui.ghost("Убрать дубли");
        duplicates.setIcon(Icons.of(Icons.Kind.TRASH, Theme.MUTED));
        duplicates.setIconTextGap(10);
        duplicates.setHorizontalAlignment(JLabel.LEFT);
        duplicates.setAlignmentX(LEFT_ALIGNMENT);
        duplicates.setMaximumSize(new Dimension(Integer.MAX_VALUE, 36));
        duplicates.setToolTipText("Найти копии ботов, запущенные мимо V.I.R.U.S., и остановить их");
        duplicates.addActionListener(e -> findDuplicates(false));

        configRow = new NavRow(Icons.of(Icons.Kind.GEAR, Theme.ACCENT), "Конфиг ботов", () -> show("config"));
        tasksRow = new NavRow(Icons.of(Icons.Kind.TASKS, Theme.ACCENT), "Задачи", () -> show("tasks"));
        deviceRow = new NavRow(Icons.of(Icons.Kind.DEVICE, Theme.ACCENT), "Устройство", () -> show("device"));
        repliesRow = new NavRow(Icons.of(Icons.Kind.REPORT, Theme.ACCENT), "Реплики бота", () -> show("replies"));

        homeRow = new NavRow(Icons.of(Icons.Kind.HOME, Theme.ACCENT), "Главная", () -> show(""));
        homeRow.setSelected(true);
        side.add(homeRow);
        side.add(Box.createVerticalStrut(14));
        side.add(indent(Ui.caption("Процессы")));
        side.add(Box.createVerticalStrut(8));
        side.add(processList);
        side.add(Box.createVerticalStrut(6));
        side.add(add);
        side.add(duplicates);
        side.add(Box.createVerticalStrut(20));
        side.add(indent(Ui.caption("Работа")));
        side.add(Box.createVerticalStrut(8));
        side.add(tasksRow);
        side.add(Box.createVerticalStrut(4));
        side.add(repliesRow);
        side.add(Box.createVerticalStrut(4));
        side.add(deviceRow);
        side.add(Box.createVerticalStrut(20));
        side.add(indent(Ui.caption("Настройка")));
        side.add(Box.createVerticalStrut(8));
        side.add(configRow);
        side.add(Box.createVerticalGlue());
        side.add(indent(Ui.label("Ctrl+1…5 — разделы", Theme.ui.deriveFont(11.5f), Theme.DIM)));
        side.add(Box.createVerticalStrut(4));
        var version = Ui.label(versionText(AutoUpdate.current()), Theme.mono.deriveFont(11.5f), Theme.DIM);
        version.setToolTipText("Номер сборки на GitHub — по нему видно, обновился ли V.I.R.U.S.");
        side.add(indent(version));

        // Главная — сводка: что работает, что с компьютером, экранами и задачами
        homePage = new HomePage(background, supervisor, tasks, devicePage, Executors.newCachedThreadPool(runnable -> {
            var thread = new Thread(runnable, "virus-home");
            thread.setDaemon(true);
            return thread;
        }), this::show,
                process -> doctor(process).active(System.currentTimeMillis()));

        center.add(homePage, "");
        center.add(processPage, "process");
        center.add(configPage, "config");
        center.add(tasksPage, "tasks");
        center.add(repliesPage, "replies");
        center.add(devicePage, "device");

        var body = Ui.transparent(new BorderLayout(16, 0));
        body.add(side, BorderLayout.WEST);
        side.setVisible(!prefs.getBoolean("side-hidden", false));
        body.add(center, BorderLayout.CENTER);

        background.add(top, BorderLayout.NORTH);
        background.add(body, BorderLayout.CENTER);

        // Всплывашка поверх всего
        toast.setOpaque(true);
        toast.setBackground(new Color(0x16, 0x1E, 0x1A));
        toast.setForeground(Theme.TEXT);
        toast.setFont(Theme.ui);
        toast.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.ACCENT_DIM),
                BorderFactory.createEmptyBorder(10, 16, 10, 16)));
        toast.setVisible(false);
        getLayeredPane().add(toast, JLayeredPane.POPUP_LAYER);
        toastTimer = new Timer(3500, e -> toast.setVisible(false));
        toastTimer.setRepeats(false);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                close();
            }

            @Override
            public void windowIconified(WindowEvent e) {
                background.stop();
            }

            @Override
            public void windowDeiconified(WindowEvent e) {
                background.start();
            }
        });

        // Разделы с клавиатуры: Ctrl+1 — главная, Ctrl+2…5 — задачи, реплики, устройство, конфиг
        var keys = List.of("", "tasks", "replies", "device", "config");

        for (var i = 0; i < keys.size(); i++) {
            var target = keys.get(i);
            var stroke = javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_1 + i, java.awt.event.InputEvent.CTRL_DOWN_MASK);
            getRootPane().getInputMap(javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW).put(stroke, "virus-go-" + i);
            getRootPane().getActionMap().put("virus-go-" + i, new javax.swing.AbstractAction() {
                @Override
                public void actionPerformed(java.awt.event.ActionEvent e) {
                    show(target);
                }
            });
        }

        homeRow.setToolTipText("Сводка: процессы, компьютер, экраны, задачи (Ctrl+1)");
        tasksRow.setToolTipText("Задачи и идеи (Ctrl+2)");
        repliesRow.setToolTipText("Что говорил бот и как это оценить (Ctrl+3)");
        deviceRow.setToolTipText("Компьютер, подсветка, экраны корпуса, подставка сна (Ctrl+4)");
        configRow.setToolTipText("Настройки ботов: токены, каналы, участники (Ctrl+5)");

        // Включён ли автозапуск — спрашиваем Планировщик в фоне, раз в полминуты (на потоке окна он подвешивал кнопки)
        var autostartPoll = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "virus-autostart-check");
            thread.setDaemon(true);
            return thread;
        });
        autostartPoll.scheduleWithFixedDelay(() -> {
            var on = autostart.refreshCached();
            SwingUtilities.invokeLater(() -> autostartSwitch.setOn(on));
        }, 0, 30, java.util.concurrent.TimeUnit.SECONDS);

        new Timer(1000, e -> refresh()).start();
        new Timer(300, e -> {
            if (view.startsWith("process:")) {
                processPage.pollLog();
            }
        }).start();

        // Проверка старой задачи ходит в планировщик Windows — не на потоке окна
        worker.submit(() -> {
            if (Autostart.oldTaskExists()) {
                SwingUtilities.invokeLater(this::showOldTaskBanner);
            }
        });

        if (Updater.justUpdated(supervisor.home())) {
            var build = AutoUpdate.current();
            new Timer(1500, e -> toast(build > 0 ? "V.I.R.U.S. обновлён до сборки " + build + "." : "V.I.R.U.S. обновлён."))
                    {{ setRepeats(false); }}.start();
        }

        // Обновления с GitHub: через полминуты после запуска, дальше раз в 5 минут
        new Timer(30_000, e -> worker.submit(this::checkUpdate)) {{ setRepeats(false); }}.start();
        new Timer(5 * 60_000, e -> worker.submit(this::checkUpdate)).start();
        // zapret: новая версия на GitHub Flowseal — скачать и поставить (через минуту после запуска и раз в 6 часов)
        Runnable zapretUpdate = () -> worker.submit(() -> {
            var result = ZapretPanel.autoUpdate(supervisor.home());

            if (result != null) {
                SwingUtilities.invokeLater(() -> toast(result));
            }
        });
        new Timer(60_000, e -> zapretUpdate.run()) {{ setRepeats(false); }}.start();
        // Telegram-прокси: скачать/обновить и держать запущенным (через полторы минуты и раз в 6 часов)
        ZapretPanel.telegramHook = () -> telegram(true);
        Runnable telegramUpdate = () -> worker.submit(() -> {
            try {
                var result = telegram(false);

                if (result != null) {
                    SwingUtilities.invokeLater(() -> toast(result));
                }
            } catch (Exception e) {
                // GitHub недоступен — попробуем в следующий раз
            }
        });
        new Timer(90_000, e -> telegramUpdate.run()) {{ setRepeats(false); }}.start();
        // «Слушает Spotify» в Discord — Music Presence, тихо и без настроек: держим запущенным
        Runnable musicPresence = () -> worker.submit(() -> MusicPresence.keep(supervisor.home()));
        new Timer(25_000, e -> musicPresence.run()) {{ setRepeats(false); }}.start();
        devicePage.stand().actions(() -> SwingUtilities.invokeLater(this::standSleep),
                () -> SwingUtilities.invokeLater(this::standWake));
        new Timer(2 * 60_000, e -> musicPresence.run()).start();
        new Timer(6 * 60 * 60_000, e -> telegramUpdate.run()).start();
        new Timer(6 * 60 * 60_000, e -> zapretUpdate.run()).start();

        // Лишние копии ботов — когда наши уже запустились, чтобы не принять их за чужие
        new Timer(20_000, e -> findDuplicates(true)) {{ setRepeats(false); }}.start();

        refresh();
        var first = supervisor.all().isEmpty() ? "" : "process:" + supervisor.all().getFirst().spec().id();
        show(first);
    }

    private static JComponent indent(JComponent component) {
        component.setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 0));
        component.setAlignmentX(LEFT_ALIGNMENT);
        return component;
    }

    /** Показать окно — из трея или по второму запуску. */
    void reveal() {
        if (!isVisible()) {
            setVisible(true);
        }

        setExtendedState(getExtendedState() & ~ICONIFIED);
        toFront();
        requestFocus();
        background.start();
    }

    private void toggleSide() {
        side.setVisible(!side.isVisible());
        prefs.putBoolean("side-hidden", !side.isVisible());
        revalidate();
        repaint();
    }

    private final AutoUpdate autoUpdate;
    /** Про токен обновлений сказали — не повторять каждые 5 минут. */
    private boolean tokenHinted;
    /** Обновление уже скачано и ждёт, пока можно будет перезапуститься. */
    private volatile int pendingBuild = -1;
    /** О какой отложенной сборке уже сказали — чтобы не повторять каждые 5 минут. */
    private int updateHeld = -1;

    /**
     * Есть ли на GitHub сборка новее. Есть — скачать, разложить и
     * перезапуститься в неё; работавшие процессы запустятся снова сами.
     */
    private void checkUpdate() {
        if (!SystemInfo.isWindows()) {
            return;
        }

        try {
            var current = AutoUpdate.current();

            if (pendingBuild < 0) {
                var release = autoUpdate.latest();

                if (!AutoUpdate.newer(release, current)) {
                    return;
                }

                // Неудачная попытка этой же сборки — не чаще раза в час, чтобы не крутиться
                var tried = prefs.getInt("update-tried", -1);

                if (tried == release.build()
                        && System.currentTimeMillis() - prefs.getLong("update-tried-at", 0) < 3_600_000L) {
                    return;
                }

                var zip = autoUpdate.download(release, supervisor.home());
                Updater.stage(supervisor.home(), List.of(zip));
                java.nio.file.Files.deleteIfExists(zip);
                pendingBuild = release.build();
            }

            SwingUtilities.invokeLater(this::applyUpdate);
        } catch (AutoUpdate.TokenException e) {
            System.out.println("[" + Virus.NAME + "] Обновление с GitHub не проверилось: " + e.getMessage());

            if (!tokenHinted) {
                tokenHinted = true;
                SwingUtilities.invokeLater(() -> toast("Обновления: " + e.getMessage() + "."));
            }
        } catch (Exception e) {
            // Нет сети до GitHub — попробуем в следующий раз, без шума
            System.out.println("[" + Virus.NAME + "] Обновление с GitHub не проверилось: " + e.getMessage());
        }
    }

    /** Перезапуск в скачанную сборку — когда ничего не потеряется. */
    private void applyUpdate() {
        if (pendingBuild < 0) {
            return;
        }

        applyUpdate(false);
    }

    /** @param now хозяин сам нажал «Обновить» — не ждать, пока остановится сервер */
    private void applyUpdate(boolean now) {
        if (pendingBuild < 0) {
            return;
        }

        // Несохранённый конфиг и заливка плагина важнее: обновимся на следующей проверке
        if (configPage.isDirty() || watches.values().stream().anyMatch(PluginWatch::deploying)) {
            toast("Скачано обновление V.I.R.U.S. (сборка " + pendingBuild + ") — поставлю, как только сохранишь конфиг.");
            return;
        }

        // Сервер Minecraft перезапуск оборвал бы посреди игры: ждём, пока его остановят
        var serverRunning = supervisor.all().stream().anyMatch(process -> ServerTools.isServer(process.spec())
                && process.state() == ManagedProcess.State.RUNNING);

        if (serverRunning && !now) {
            if (updateHeld != pendingBuild) {
                updateHeld = pendingBuild;
                toast("Есть обновление V.I.R.U.S. (сборка " + pendingBuild + ") — поставлю, когда остановишь сервер. "
                        + "Или нажми «Обновить».");
            }

            return;
        }

        var build = pendingBuild;
        toast("Обновляюсь до сборки " + build + " — перезапуск через 10 секунд.");
        Virus.notifyTray("V.I.R.U.S. обновляется", "Сборка " + build + " с GitHub. Процессы запустятся снова сами.");

        new Timer(10_000, e -> {
            try {
                prefs.putInt("update-tried", build);
                prefs.putLong("update-tried-at", System.currentTimeMillis());
                supervisor.rememberRunning();
                Updater.launch(supervisor.home());
                setVisible(false);
                new Thread(quit, "virus-update").start();
            } catch (java.io.IOException ex) {
                pendingBuild = -1;
                toast("Обновление не запустилось: " + ex.getMessage());
            }
        }) {{ setRepeats(false); }}.start();
    }

    /** «Обновить»: сперва GitHub, а если там новее нет — выбрать архив вручную. */
    private void updateNow() {
        if (pendingBuild > 0) {
            applyUpdate(true);
            return;
        }

        toast("Смотрю, что есть на GitHub…");
        worker.submit(() -> {
            try {
                var release = autoUpdate.latest();

                if (AutoUpdate.newer(release, AutoUpdate.current())) {
                    var zip = autoUpdate.download(release, supervisor.home());
                    Updater.stage(supervisor.home(), List.of(zip));
                    java.nio.file.Files.deleteIfExists(zip);
                    pendingBuild = release.build();
                    SwingUtilities.invokeLater(() -> applyUpdate(true));
                    return;
                }

                SwingUtilities.invokeLater(() -> {
                    toast("Стоит последняя сборка" + (AutoUpdate.current() > 0 ? " (" + AutoUpdate.current() + ")" : "")
                            + ". Можно выбрать архив вручную.");
                    chooseUpdate();
                });
            } catch (Exception e) {
                var why = e instanceof AutoUpdate.TokenException ? "Обновления: " + e.getMessage() + ". Пока выбери архив вручную."
                        : "GitHub не ответил — выбери архив вручную.";
                SwingUtilities.invokeLater(() -> {
                    toast(why);
                    chooseUpdate();
                });
            }
        });
    }

    /** Обновление из присланного архива: разложить, закрыться, перенести, запуститься. */
    private void chooseUpdate() {
        var chosen = NativeFiles.open(this, "Присланное обновление V.I.R.U.S.", "update", true,
                "zip", "jar", "bat", "example", "js");

        if (chosen.isEmpty()) {
            return;
        }

        worker.submit(() -> {
            try {
                var files = Updater.stage(supervisor.home(), chosen);

                SwingUtilities.invokeLater(() -> {
                    if (JOptionPane.showConfirmDialog(this, "<html>Обновлю: <b>" + String.join(", ", files)
                                    + "</b>.<br><br>V.I.R.U.S. остановит процессы, закроется и через пару секунд "
                                    + "запустится уже новым. Настройки и данные не трогаются.</html>",
                            Virus.NAME, JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
                        return;
                    }

                    try {
                        Updater.launch(supervisor.home());
                        setVisible(false);
                        new Thread(quit, "virus-update").start();
                    } catch (java.io.IOException e) {
                        toast("Обновление не запустилось: " + e.getMessage());
                    }
                });
            } catch (java.io.IOException e) {
                SwingUtilities.invokeLater(() -> toast("Не обновить: " + e.getMessage()));
            }
        });
    }

    private void close() {
        if (configPage.isDirty() && JOptionPane.showConfirmDialog(this,
                "Изменения в конфиге не сохранены. Закрыть окно без сохранения?", Virus.NAME,
                JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
            return;
        }

        if (!tray) {
            // Трея нет — спрятаться некуда, закрытие окна значит выход
            confirmQuit();
            return;
        }

        setVisible(false);
        background.stop();
        tasksPage.flush();

        if (!trayHintShown) {
            trayHintShown = true;
            Virus.notifyTray("V.I.R.U.S. работает в трее", "Боты продолжают работать. Открыть окно — двойной клик по значку.");
        }
    }

    void onDiscord(Runnable action) {
        onDiscord = action;
    }

    /**
     * Ищет лишние копии ботов. При запуске V.I.R.U.S. — тихо: найдутся —
     * плашка; по кнопке — с ответом в любом случае.
     */
    private void findDuplicates(boolean quiet) {
        worker.submit(() -> {
            var copies = Duplicates.find(supervisor);
            var oldTask = Autostart.oldTaskExists();

            SwingUtilities.invokeLater(() -> {
                if (copies.isEmpty() && !oldTask) {
                    if (!quiet) {
                        toast("Лишних копий нет.");
                    }
                    return;
                }

                if (quiet) {
                    if (!copies.isEmpty()) {
                        showDuplicatesBanner(copies.size());
                    }
                    return;
                }

                var list = new StringBuilder();

                for (var copy : copies) {
                    list.append("<br>• <b>").append(ConfigPage.escape(copy.what())).append("</b> (PID ")
                            .append(copy.pid()).append(")<br><font color='#7C8C84'>")
                            .append(ConfigPage.escape(shorten(copy.commandLine()))).append("</font>");
                }

                var text = "<html><body style='width:520px'>"
                        + (copies.isEmpty() ? "Видимых копий нет, но стоит старая задача автозапуска "
                                + "<b>VoiceBridgeBot</b>. Она запускает бота в фоновом сеансе Windows — "
                                + "обычной программе его не видно — и перезапускает после остановки."
                            : "Найдены копии ботов, запущенные мимо V.I.R.U.S.:" + list
                                + (oldTask ? "<br><br>Их запускает старая задача автозапуска <b>VoiceBridgeBot</b> "
                                    + "и перезапускает после остановки — поэтому простое «остановить» не помогает."
                                    : ""))
                        + (oldTask ? "<br><br>Нажми «Убрать всё»: V.I.R.U.S. удалит задачу и остановит все копии. "
                                + "Windows спросит разрешение администратора — ответь «Да»."
                            : "<br><br>Остановить их? Свои процессы V.I.R.U.S. не тронет.")
                        + "</body></html>";

                if (oldTask) {
                    var answer = JOptionPane.showOptionDialog(this, text, Virus.NAME, JOptionPane.OK_CANCEL_OPTION,
                            JOptionPane.WARNING_MESSAGE, null, new Object[] { "Убрать всё", "Отмена" }, "Убрать всё");

                    if (answer == 0) {
                        cleanAsAdmin();
                    }
                    return;
                }

                if (JOptionPane.showConfirmDialog(this, text, Virus.NAME, JOptionPane.OK_CANCEL_OPTION,
                        JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION) {
                    worker.submit(() -> {
                        var killed = Duplicates.kill(copies);
                        SwingUtilities.invokeLater(() -> {
                            toast("Остановлено лишних копий: " + killed + ".");
                            clearBanners();
                        });
                    });
                }
            });
        });
    }

    /** Задача и копии — с правами администратора; потом проверяем, что вышло. */
    private void cleanAsAdmin() {
        toast("Жду разрешения Windows…");

        worker.submit(() -> {
            var ran = Duplicates.cleanAsAdmin(supervisor);
            var leftTask = Autostart.oldTaskExists();
            var left = Duplicates.find(supervisor);

            SwingUtilities.invokeLater(() -> {
                if (!ran) {
                    toast("Без разрешения администратора задачу не убрать.");
                } else if (leftTask || !left.isEmpty()) {
                    toast("Убралось не всё: " + (leftTask ? "задача осталась" : "копий осталось " + left.size()) + ".");
                } else {
                    toast("Готово: старая задача удалена, лишних копий нет.");
                    clearBanners();
                }
            });
        });
    }

    private void clearBanners() {
        banners.removeAll();
        banners.revalidate();
        banners.repaint();
    }

    private static String shorten(String line) {
        return line == null ? "" : line.length() > 160 ? line.substring(0, 157) + "…" : line;
    }

    private void showDuplicatesBanner(int count) {
        var banner = new Ui.Card(new BorderLayout(12, 0), Theme.alpha(Theme.WARN, 26));
        banner.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 10));
        banner.add(Ui.label("<html>Работают лишние копии ботов мимо V.I.R.U.S.: <b>" + count + "</b>. Из-за них "
                + "бот может отвечать через раз или дважды.</html>", Theme.ui.deriveFont(13f),
                new Color(0xFF, 0xD7, 0x9A)), BorderLayout.CENTER);
        var fix = Ui.button("Разобраться");
        fix.addActionListener(e -> findDuplicates(false));
        banner.add(fix, BorderLayout.EAST);
        banners.add(banner);
        banners.revalidate();
    }

    /** Подпись версии: номер сборки с GitHub или «своя сборка», если собрано не там. */
    static String versionText(int build) {
        return build > 0 ? "Версия: сборка " + build : "Версия: своя сборка";
    }

    /** Свой адрес Bot API из настроек бота — его тоже проверяем на связь. */
    private String bridgeApi() {
        try {
            return config.exists() ? config.read().values().getOrDefault("bridge.telegram.api", "").strip() : "";
        } catch (java.io.IOException e) {
            return "";
        }
    }

    /** Имена папок проектов — подсказки для поля «Проект» у задач. */
    private List<String> projectNames() {
        try {
            return new Projects(supervisor.home()).list().stream()
                    .map(path -> path.getFileName().toString()).toList();
        } catch (java.io.IOException e) {
            return List.of();
        }
    }

    private void confirmQuit() {
        if (JOptionPane.showConfirmDialog(this, "Остановить все процессы и выключить V.I.R.U.S.?", Virus.NAME,
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION) {
            setVisible(false);
            new Thread(quit, "virus-quit").start();
        }
    }

    private void show(String next) {
        if (view.equals("config") && !next.equals("config") && configPage.isDirty()
                && JOptionPane.showConfirmDialog(this, "Изменения в конфиге не сохранены. Уйти без сохранения?",
                Virus.NAME, JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
            return;
        }

        if (view.equals("device") && !next.equals("device")) {
            devicePage.closed();
        }

        view = next;

        if (next.startsWith("process:")) {
            var process = supervisor.get(next.substring("process:".length()));

            if (process == null) {
                show("");
                return;
            }

            processPage.show(process);
            pages.show(center, "process");
        } else if (next.equals("config")) {
            configPage.reload();
            pages.show(center, "config");
        } else if (next.equals("device")) {
            devicePage.opened();
            pages.show(center, "device");
        } else if (next.equals("replies")) {
            repliesPage.reload();
            pages.show(center, "replies");
        } else if (next.equals("tasks")) {
            tasksPage.reload();
            pages.show(center, "tasks");
        } else {
            pages.show(center, "");
        }

        rows.forEach((id, row) -> row.setSelected(view.equals("process:" + id)));
        homeRow.setSelected(view.isEmpty());
        configRow.setSelected(view.equals("config"));
        tasksRow.setSelected(view.equals("tasks"));
        repliesRow.setSelected(view.equals("replies"));
        deviceRow.setSelected(view.equals("device"));
    }

    private void refresh() {
        var all = supervisor.all();
        var ids = all.stream().map(process -> process.spec().id()).toList();

        // Набор процессов поменялся — пересобираем список
        if (!ids.equals(new ArrayList<>(rows.keySet()))) {
            rows.clear();
            processList.removeAll();

            for (var process : all) {
                var id = process.spec().id();
                var row = new ProcessRow(() -> show("process:" + id));
                rows.put(id, row);
                processList.add(row);
                processList.add(Box.createVerticalStrut(4));
            }

            processList.revalidate();
            processList.repaint();
        }

        for (var process : all) {
            // Упал — красная вспышка подсветкой (один раз на падение)
            var state = process.state();
            var before = lastStates.put(process.spec().id(), state);

            if (before == ManagedProcess.State.RUNNING
                    && (state == ManagedProcess.State.FAILED || state == ManagedProcess.State.WAITING)) {
                devicePage.signal(Theme.ERROR);
            }

            rows.get(process.spec().id()).update(process, doctor(process).active(System.currentTimeMillis()));
            watch(process);
            care(process);
        }

        // zapret упал — от администратора чиним сами: скачать, если нет, переставить службу и запустить снова
        all.stream().filter(process -> process.spec().id().equals(Zapret.ID)
                && (process.state() == ManagedProcess.State.FAILED || process.state() == ManagedProcess.State.WAITING))
                .findFirst().ifPresent(this::healZapret);

        // Telegram-прокси запустили, а файла нет (ещё не скачан или удалён антивирусом) — скачать и запустить
        all.stream().filter(process -> process.spec().id().equals(TgProxy.ID)
                && (process.state() == ManagedProcess.State.FAILED || process.state() == ManagedProcess.State.WAITING)
                && !java.nio.file.Files.isRegularFile(new TgProxy(supervisor.home()).exe()))
                .findFirst().ifPresent(process -> healTelegram());

        // Сторожу — кого закрыть, если V.I.R.U.S. исчезнет не штатно
        ChildGuard.update(all.stream().map(process -> process.toJson().get("pid"))
                .filter(pid -> pid instanceof Number).map(pid -> ((Number) pid).longValue()).toList());

        // Что запущено — запомнить: после перезагрузки компьютера V.I.R.U.S. запустит это сам
        // Пока компьютер «спит» на подставке, остановленные процессы не забываем: после сна они вернутся
        if (!standAsleep) {
            supervisor.track();
        }

        // Состояние процессов — на табло экрана в корпусе: id → «off», «start», «run», «error»
        var states = new java.util.LinkedHashMap<String, String>();
        var now = System.currentTimeMillis();
        all.forEach(process -> states.put(process.spec().id(), ScreenBoard.status(process.state(),
                process.toJson().get("startedAt") instanceof Long since ? now - since : Long.MAX_VALUE,
                !doctor(process).active(now).isEmpty())));
        devicePage.processStates(states);

        rows.forEach((id, row) -> row.setSelected(view.equals("process:" + id)));

        if (view.startsWith("process:")) {
            processPage.refresh();
        } else if (view.isEmpty()) {
            homePage.refresh();
        }

        autostartSwitch.setOn(autostart.enabledCached());
        var doing = tasksStore.all().stream().filter(task -> task.status == TaskStore.Status.DOING).count();
        tasksRow.setPill(doing > 0 ? String.valueOf(doing) : "", "Столько задач сейчас в работе");
    }

    /** Меню «Подсветка» для трея. */
    java.awt.Menu lightingMenu() {
        return devicePage.trayMenu();
    }

    /** Доктор процесса — слушает его консоль с первой строки. */
    /**
     * Telegram-прокси: скачать или обновить, запустить, а в первый раз (или по
     * кнопке) — отдать Telegram ссылку на прокси. null — ничего нового.
     */
    private String telegram(boolean connect) throws Exception {
        if (!SystemInfo.isWindows()) {
            return "Telegram-прокси — только для Windows.";
        }

        var proxy = new TgProxy(supervisor.home());
        var process = supervisor.get(TgProxy.ID);

        if (process == null) {
            supervisor.put(TgProxy.defaultSpec());
            process = supervisor.get(TgProxy.ID);
        }

        var target = process;
        var updated = proxy.ensure(target::stop);
        var running = target.state() == ManagedProcess.State.RUNNING || target.state() == ManagedProcess.State.WAITING;

        if (!running || updated) {
            target.start();
            Thread.sleep(3000);
        }

        var first = !java.nio.file.Files.exists(proxy.folder().resolve("linked.txt"));

        if (connect || first) {
            // Ссылка — и в буфер: если Telegram не открылся сам, её можно вставить в «Избранное» и нажать
            var link = proxy.link();
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(link), null);

            try {
                java.awt.Desktop.getDesktop().browse(java.net.URI.create(link));
            } catch (Exception e) {
                return "Ссылка на прокси скопирована. Вставь её в «Избранное» в Telegram и нажми по ней — «Подключиться».";
            }

            java.nio.file.Files.writeString(proxy.folder().resolve("linked.txt"), "1");
            return "Telegram-прокси " + proxy.version() + " работает. В Telegram откроется окно «Прокси» — нажми "
                    + "«Подключиться». Не открылось — ссылка уже в буфере: вставь её в «Избранное» и нажми.";
        }

        return updated ? "Telegram-прокси обновлён до " + proxy.version() + "." : null;
    }

    private long telegramHealedAt;

    private void healTelegram() {
        var now = System.currentTimeMillis();

        if (now - telegramHealedAt < 10 * 60_000) {
            return;
        }

        telegramHealedAt = now;
        var process = supervisor.get(TgProxy.ID);

        if (process != null) {
            process.stop();
        }

        toast("Telegram-прокси ещё не скачан — скачиваю с GitHub Flowseal…");
        worker.submit(() -> {
            String result;

            try {
                result = telegram(false);
                result = result == null ? "Telegram-прокси скачан и запущен." : result;
            } catch (Exception e) {
                result = "Telegram-прокси: " + e.getMessage();
            }

            var text = result;
            SwingUtilities.invokeLater(() -> toast(text));
        });
    }

    /** Подставка сна: что было запущено и была ли подсветка погашена до сна. */
    private volatile boolean standAsleep;
    private List<String> sleptProcesses = List.of();
    private boolean darkBeforeSleep;
    private String powerPlanBeforeSleep = "";

    /** Фигурка на подставке: остановить процессы, погасить подсветку, экраны и мониторы, тихий режим питания. */
    private void standSleep() {
        if (standAsleep) {
            return;
        }

        standAsleep = true;
        sleptProcesses = supervisor.all().stream()
                .filter(process -> process.state() == ManagedProcess.State.RUNNING || process.state() == ManagedProcess.State.WAITING)
                .map(process -> process.spec().id()).toList();
        darkBeforeSleep = devicePage.dark();
        sleptProcesses.forEach(id -> supervisor.get(id).stop());

        if (!darkBeforeSleep) {
            devicePage.setDark(true);
        }

        worker.submit(() -> {
            powerPlanBeforeSleep = Power.activePlan();
            Power.setPlan(Power.SAVER);
            Power.monitors(false);
        });
        toast("Подставка: спокойной ночи — процессы остановлены, подсветка и экраны погашены.");
    }

    /** Фигурку убрали: всё как было до сна. */
    private void standWake() {
        if (!standAsleep) {
            return;
        }

        standAsleep = false;
        var plan = powerPlanBeforeSleep;
        worker.submit(() -> {
            Power.monitors(true);

            if (!plan.isBlank()) {
                Power.setPlan(plan);
            }
        });

        if (!darkBeforeSleep) {
            devicePage.setDark(false);
        }

        for (var id : sleptProcesses) {
            var process = supervisor.get(id);

            if (process != null) {
                process.start();
            }
        }

        toast("Подставка: с добрым утром — запускаю всё, что работало.");
    }

    private long zapretHealedAt;

    /** Не чаще раза в 10 минут: переустановить службу zapret и перезапустить смотрителя. */
    private void healZapret(ManagedProcess process) {
        var now = System.currentTimeMillis();

        if (!Admin.is() || now - zapretHealedAt < 10 * 60_000) {
            return;
        }

        zapretHealedAt = now;
        toast("zapret упал — переставляю службу и запускаю снова…");
        worker.submit(() -> {
            var zapret = new Zapret(supervisor.home());
            String problem;

            try {
                if (zapret.version().isEmpty()) {
                    zapret.download(zapret.latest());
                }

                problem = zapret.apply(true);
            } catch (Exception e) {
                problem = e.getMessage();
            }

            var result = problem;
            SwingUtilities.invokeLater(() -> {
                if (result == null) {
                    toast("zapret починен: служба переставлена и запущена.");
                    process.restart();
                } else {
                    toast("zapret сам не починился: " + result);
                }
            });
        });
    }

    private Doctor doctor(ManagedProcess process) {
        return doctors.computeIfAbsent(process.spec().id(), id -> {
            var doctor = new Doctor();
            process.log().listen(line -> {
                var issue = doctor.feed(line.text(), line.time());

                if (issue != null) {
                    SwingUtilities.invokeLater(() -> {
                        devicePage.signal(Theme.WARN);
                        toast(process.spec().name() + ": " + issue.title());
                        Virus.notifyTray(process.spec().name() + ": " + issue.title(), issue.advice());
                    });
                }
            });
            return doctor;
        });
    }

    /** Кнопка на плашке доктора. */
    private void cure(String action) {
        if (action.startsWith("config:")) {
            show("config");

            if (view.equals("config")) {
                configPage.focus(action.substring("config:".length()));
            }
        } else if (action.equals("duplicates")) {
            findDuplicates(false);
        } else if (action.equals("ollama")) {
            worker.submit(() -> {
                var started = startOllama();
                SwingUtilities.invokeLater(() -> toast(started ? "Запускаю Ollama — через несколько секунд бот снова "
                        + "сможет говорить." : "Ollama не нашлась — запусти её из меню «Пуск»."));
            });
        }
    }

    /** Приложение Ollama: обычно %LOCALAPPDATA%\Programs\Ollama. */
    private static boolean startOllama() {
        var local = System.getenv("LOCALAPPDATA");

        try {
            if (local != null) {
                var app = java.nio.file.Path.of(local, "Programs", "Ollama", "ollama app.exe");

                if (java.nio.file.Files.isRegularFile(app)) {
                    new ProcessBuilder(app.toString()).start();
                    return true;
                }
            }

            new ProcessBuilder("ollama", "serve").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    /** Автообновление плагина у сервера; null — процесс не сервер. Включённое — запускается само. */
    private PluginWatch watch(ManagedProcess process) {
        if (!ServerTools.isServer(process.spec())) {
            return null;
        }

        return watches.computeIfAbsent(process.spec().id(), id -> {
            var watch = new PluginWatch(process, (text, good) -> SwingUtilities.invokeLater(() -> {
                devicePage.signal(good ? Theme.ACCENT : Theme.ERROR);
                toast(text);
                Virus.notifyTray(good ? "Плагин обновлён" : "Плагин: что-то не так", text);
                process.log().add(java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                        + " [V.I.R.U.S.] " + (good ? "✓ " : "✗ ") + text);
            }));
            watch.start();
            return watch;
        });
    }

    /** Забота о сервере: игроки, снимки, плагин с GitHub; null — процесс не сервер. */
    private ServerCare care(ManagedProcess process) {
        if (!ServerTools.isServer(process.spec())) {
            return null;
        }

        return cares.computeIfAbsent(process.spec().id(), id -> {
            var care = new ServerCare(process, (text, good) -> SwingUtilities.invokeLater(() -> {
                toast(text);
                process.log().add(java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                        + " [V.I.R.U.S.] " + (good ? "✓ " : "✗ ") + text);
            }));
            care.start();
            return care;
        });
    }

    /** Значок «сколько настроек не хватает» у пункта конфига. */
    void refreshMissing() {
        worker.submit(() -> {
            var missing = configPage.missing();
            SwingUtilities.invokeLater(() -> configRow.setPill(missing > 0 ? String.valueOf(missing) : "",
                    "Столько настроек из новой версии нет в твоём файле"));
        });
    }

    private void editProcess(ManagedProcess process) {
        var result = ProcessDialog.ask(this, process == null ? null : process.spec());

        try {
            switch (result) {
                case ProcessDialog.Saved saved -> {
                    supervisor.put(saved.spec());
                    toast(process == null ? "Процесс добавлен" : "Сохранено. Новая команда — со следующего запуска.");
                    refresh();
                    show("process:" + saved.spec().id());
                }
                case ProcessDialog.Deleted deleted -> {
                    supervisor.remove(deleted.id());
                    refresh();
                    show("");
                }
                case ProcessDialog.Cancelled cancelled -> {
                    // ничего
                }
            }
        } catch (IOException e) {
            toast("Не сохранилось: " + e.getMessage());
        }
    }

    private void configSaved(boolean restart) {
        refreshMissing();

        if (!restart) {
            return;
        }

        var running = supervisor.all().stream()
                .filter(process -> process.state() == ManagedProcess.State.RUNNING)
                .toList();

        if (running.isEmpty()) {
            toast("Сохранено. Запущенных процессов нет.");
            return;
        }

        worker.submit(() -> running.forEach(ManagedProcess::restart));
        toast("Сохранено, перезапускаю: " + String.join(", ",
                running.stream().map(process -> process.spec().name()).toList()));
    }

    private void setAutostart(boolean on) {
        // schtasks может думать секунды — не на потоке окна
        worker.submit(() -> {
            try {
                if (on) {
                    autostart.enable();
                } else {
                    autostart.disable();
                }

                SwingUtilities.invokeLater(() -> toast(on ? "V.I.R.U.S. будет запускаться при входе в Windows"
                        : "Автозапуск выключен"));
            } catch (IOException e) {
                SwingUtilities.invokeLater(() -> {
                    autostartSwitch.setOn(!on);
                    toast("Не вышло: " + e.getMessage());
                });
            }
        });
    }

    /** Отчёт для разбора: собрать и показать, где лежит. */
    private void makeReport() {
        toast("Собираю отчёт…");

        worker.submit(() -> {
            try {
                var zip = Reporter.build(supervisor.home(), supervisor, config.file());
                SwingUtilities.invokeLater(() -> toast("Отчёт готов: reports/" + zip.getFileName()));
                showInExplorer(zip);
            } catch (IOException e) {
                SwingUtilities.invokeLater(() -> toast("Отчёт не собрался: " + e.getMessage()));
            }
        });
    }

    /** Открывает Проводник с выделенным файлом; не Windows — просто папку. */
    private static void showInExplorer(java.nio.file.Path file) {
        try {
            if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                new ProcessBuilder("explorer.exe", "/select,", file.toString()).start();
            } else if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().open(file.getParent().toFile());
            }
        } catch (IOException | UnsupportedOperationException e) {
            // Не открылось — путь уже показан в подсказке
        }
    }

    private void showOldTaskBanner() {
        var banner = new Ui.Card(new BorderLayout(12, 0), Theme.alpha(Theme.WARN, 26));
        banner.setBorder(BorderFactory.createEmptyBorder(10, 14, 10, 14));
        banner.add(Ui.label("<html>Стоит старая задача автозапуска <b>VoiceBridgeBot</b> — она запускает бота мимо "
                + "V.I.R.U.S. и перезапускает после остановки, поэтому работают две копии. Нажми «Убрать» — "
                + "Windows спросит разрешение администратора.</html>", Theme.ui.deriveFont(13f), new Color(0xFF, 0xD7, 0x9A)),
                BorderLayout.CENTER);
        var fix = Ui.button("Убрать");
        fix.setToolTipText("Удалить задачу и остановить запущенные ею копии — Windows спросит разрешение");
        fix.addActionListener(e -> cleanAsAdmin());
        banner.add(fix, BorderLayout.EAST);
        banners.add(banner);
        banners.revalidate();
    }

    void toast(String text) {
        toast.setText(text);
        var size = toast.getPreferredSize();
        var pane = getLayeredPane();
        toast.setBounds((pane.getWidth() - size.width) / 2, pane.getHeight() - size.height - 30, size.width, size.height);
        toast.setVisible(true);
        toastTimer.restart();
    }

    /** Строка процесса в боковой панели. */
    private static final class ProcessRow extends JPanel {

        private final Ui.Dot dot = new Ui.Dot();
        private final JLabel name = Ui.label("", Theme.ui.deriveFont(Font.BOLD), Theme.TEXT);
        private final JLabel sub = Ui.muted("", 12f);
        private boolean selected;
        private boolean hover;

        ProcessRow(Runnable open) {
            super(new BorderLayout(10, 0));
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder(9, 8, 9, 10));
            setAlignmentX(LEFT_ALIGNMENT);
            setMaximumSize(new Dimension(Integer.MAX_VALUE, 58));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));

            var texts = Ui.transparent(new BorderLayout(0, 2));
            texts.add(name, BorderLayout.NORTH);
            texts.add(sub, BorderLayout.CENTER);
            add(dot, BorderLayout.WEST);
            add(texts, BorderLayout.CENTER);

            addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    open.run();
                }

                @Override
                public void mouseEntered(MouseEvent e) {
                    hover = true;
                    repaint();
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    hover = false;
                    repaint();
                }
            });
        }

        void update(ManagedProcess process, List<Doctor.Issue> issues) {
            var json = process.toJson();
            var state = process.state();
            dot.setState(state);
            name.setText(process.spec().name());

            String text;

            if (state == ManagedProcess.State.RUNNING && json.get("startedAt") instanceof Long since) {
                text = "работает " + ProcessPage.uptime(since);
            } else if (!String.valueOf(json.get("note")).isBlank()) {
                text = String.valueOf(json.get("note"));
            } else {
                text = ProcessPage.STATE_NAMES.get(state);
            }

            // Поломка, которую узнал доктор, важнее «работает 2 ч»
            if (!issues.isEmpty()) {
                text = issues.getFirst().title();
            }

            sub.setForeground(issues.isEmpty() ? Theme.MUTED : Theme.WARN);
            sub.setText(text);
            setToolTipText(text);
        }

        void setSelected(boolean selected) {
            if (this.selected != selected) {
                this.selected = selected;
                repaint();
            }
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            if (selected || hover) {
                var g = (Graphics2D) graphics.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(selected ? new Color(0x18, 0x22, 0x1D) : new Color(0x13, 0x1A, 0x17));
                g.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);

                if (selected) {
                    g.setColor(Theme.LINE_2);
                    g.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 12, 12);
                    g.setColor(Theme.ACCENT);
                    g.fillRoundRect(0, 10, 3, getHeight() - 20, 3, 3);
                }

                g.dispose();
            }

            super.paintComponent(graphics);
        }
    }

    /** Пункт меню: «⚙ Конфиг ботов» со значком-счётчиком. */
    private static final class NavRow extends JPanel {

        private final JLabel pill = Ui.label("", Theme.ui.deriveFont(Font.BOLD, 11f), Theme.WARN);
        private boolean selected;
        private boolean hover;

        NavRow(javax.swing.Icon icon, String text, Runnable open) {
            super(new BorderLayout(10, 0));
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder(9, 10, 9, 10));
            setAlignmentX(LEFT_ALIGNMENT);
            setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            add(new JLabel(icon), BorderLayout.WEST);
            add(Ui.text(text), BorderLayout.CENTER);
            add(pill, BorderLayout.EAST);

            addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    open.run();
                }

                @Override
                public void mouseEntered(MouseEvent e) {
                    hover = true;
                    repaint();
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    hover = false;
                    repaint();
                }
            });
        }

        void setPill(String text) {
            pill.setText(text);
        }

        void setPill(String text, String tip) {
            pill.setText(text);
            pill.setToolTipText(tip);
        }

        void setSelected(boolean selected) {
            this.selected = selected;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            if (selected || hover) {
                var g = (Graphics2D) graphics.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(selected ? new Color(0x18, 0x22, 0x1D) : new Color(0x13, 0x1A, 0x17));
                g.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
                g.dispose();
            }

            super.paintComponent(graphics);
        }
    }

    /** Для проверки снимком: фон окна. */
    MatrixBackground background() {
        return background;
    }

    boolean hasConfigOpen() {
        return view.equals("config");
    }

    void openConfig() {
        show("config");
    }

    void openProcess(String id) {
        show("process:" + id);
    }
}
