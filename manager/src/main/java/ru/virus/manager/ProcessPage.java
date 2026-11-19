package ru.virus.manager;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.JLabel;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Toolkit;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/**
 * Страница одного процесса: что с ним, кнопки и его консоль.
 */
final class ProcessPage extends Ui.Card {

    static final Map<ManagedProcess.State, String> STATE_NAMES = Map.of(
            ManagedProcess.State.RUNNING, "работает",
            ManagedProcess.State.STOPPED, "остановлен",
            ManagedProcess.State.STOPPING, "останавливается",
            ManagedProcess.State.WAITING, "перезапуск",
            ManagedProcess.State.FAILED, "упал");

    private final JLabel title = Ui.label("", Theme.ui.deriveFont(Font.BOLD, 22f), Theme.TEXT);
    private final Ui.Badge badge = new Ui.Badge();
    private final JLabel meta = Ui.label("", Theme.mono.deriveFont(12f), Theme.MUTED);
    private final JLabel note = Ui.label("", Theme.ui.deriveFont(13f), new java.awt.Color(0xFF, 0xB3, 0xBB));
    private final JButton start = Ui.primary("Запустить");
    private final JButton restart = Ui.button("Перезапустить");
    private final JButton stop = Ui.danger("Остановить");
    private final JButton edit = Ui.button("Изменить");
    private final JButton files = Ui.button("Файлы");
    private final JButton newWorld = Ui.button("Пересоздать мир");
    private final JButton plugin = Ui.button("Заменить плагин");
    private final JButton rollback = Ui.button("Откатить мир");
    /** Автообновление: собрал плагин — он сам встаёт на сервер. */
    private final Ui.Switch autoDeploy = new Ui.Switch(false);
    private final JLabel autoLabel = Ui.muted("автообновление из сборки", 12.5f);
    private java.util.function.Function<ManagedProcess, PluginWatch> watches = process -> null;
    /** Плашка доктора: что сломалось и что нажать. */
    private final javax.swing.JPanel doctorBanner = Ui.transparent(new BorderLayout(14, 4));
    private final JLabel doctorTitle = Ui.label("", Theme.ui.deriveFont(Font.BOLD, 14f), Theme.WARN);
    private final javax.swing.JTextArea doctorAdvice = new javax.swing.JTextArea();
    private final JButton doctorAction = Ui.button("");
    private final JButton doctorDismiss = Ui.ghost("Понятно");
    private java.util.function.Function<ManagedProcess, Doctor> doctors = process -> null;
    private Consumer<String> cure = action -> { };
    private String doctorActionId = "";
    /** Сервер Minecraft: три меню вместо ряда кнопок и строка «кто в игре». */
    private final javax.swing.JPanel serverButtons = Ui.transparent(new FlowLayout(FlowLayout.LEFT, 8, 0));
    private final JButton worldMenu = Ui.button("Мир");
    private final JButton pluginMenu = Ui.button("Плагин");
    private final JButton settingsMenu = Ui.button("Настройки");
    private final JLabel players = Ui.muted("", 12.5f);
    private final JLabel serverInfo = Ui.muted("", 12.5f);
    /** Плашка «сервер ещё не установлен». */
    private final javax.swing.JPanel installBanner = Ui.transparent(new BorderLayout(14, 4));
    private boolean installDismissed;
    private java.util.function.Function<ManagedProcess, ServerCare> cares = process -> null;
    private SpecSaver saver = spec -> { };
    private java.nio.file.Path home = java.nio.file.Path.of(".");
    /** Размер мира считается не на каждом обновлении — раз в полминуты, на рабочем потоке. */
    private volatile long worldBytes = -1;
    private long worldCountedAt;

    /** Сохранить описание процесса (V.I.R.U.S. запишет его в processes.json). */
    interface SpecSaver {
        void save(ProcessSpec spec) throws java.io.IOException;
    }
    /** Настройки zapret — только на его странице. */
    private final ZapretPanel zapretPanel;
    private final JTextField commandLine = new JTextField();
    private final JLabel inputHint = Ui.muted("", 12f);
    private final JTextField filter = new JTextField();
    private final ConsoleView console = new ConsoleView();
    private final ExecutorService worker;

    private ManagedProcess process;
    private ManagedProcess zapretFor;
    private long seq;

    ProcessPage(MatrixBackground background, ExecutorService worker, Consumer<ManagedProcess> onEdit) {
        super(new BorderLayout(0, 14));
        this.worker = worker;
        this.onEditProcess = onEdit;
        setBorder(BorderFactory.createEmptyBorder(20, 22, 20, 22));
        Ui.rippleThrough(this, background);

        // Шапка: имя, значок состояния, сведения, кнопки
        var head = Ui.transparent(new BorderLayout(0, 6));
        var titleRow = Ui.transparent(new FlowLayout(FlowLayout.LEFT, 0, 0));
        titleRow.add(title);
        titleRow.add(Box.createHorizontalStrut(12));
        titleRow.add(badge);
        head.add(titleRow, BorderLayout.NORTH);
        head.add(meta, BorderLayout.CENTER);

        var buttons = Ui.transparent(new FlowLayout(FlowLayout.LEFT, 8, 0));
        start.setIcon(Icons.of(Icons.Kind.PLAY, new java.awt.Color(0x04, 0x14, 0x0B)));
        restart.setIcon(Icons.of(Icons.Kind.RESTART, Theme.TEXT));
        stop.setIcon(Icons.of(Icons.Kind.STOP, Theme.ERROR));
        edit.setIcon(Icons.of(Icons.Kind.EDIT, Theme.MUTED));
        files.setIcon(Icons.of(Icons.Kind.FOLDER, Theme.ACCENT));

        for (var button : new JButton[] { start, restart, stop, edit, files }) {
            button.setIconTextGap(8);
        }

        buttons.add(start);
        buttons.add(restart);
        buttons.add(stop);
        var secondary = Ui.transparent(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        edit.setToolTipText("Изменить процесс");
        secondary.add(edit);
        files.setToolTipText("Открыть папку процесса в Проводнике — туда можно докинуть файлы");
        files.addActionListener(e -> openFolder());
        secondary.add(files);

        // Только у сервера Minecraft: всё, кроме запуска, — в трёх меню
        newWorld.addActionListener(e -> recreateWorld());
        plugin.addActionListener(e -> replacePlugin());
        rollback.addActionListener(e -> rollbackWorld());
        autoDeploy.onChange(this::toggleAutoDeploy);
        worldMenu.setIcon(Icons.of(Icons.Kind.FOLDER, Theme.ACCENT));
        worldMenu.setToolTipText("Снимки мира, откат, новый мир");
        worldMenu.addActionListener(e -> worldPopup().show(worldMenu, 0, worldMenu.getHeight()));
        pluginMenu.setIcon(Icons.of(Icons.Kind.PLUS, Theme.ACCENT));
        pluginMenu.setToolTipText("Заменить плагин, взять свежий с GitHub, автообновление из сборки");
        pluginMenu.addActionListener(e -> pluginPopup().show(pluginMenu, 0, pluginMenu.getHeight()));
        settingsMenu.setIcon(Icons.of(Icons.Kind.GEAR, Theme.MUTED));
        settingsMenu.setToolTipText("Память, автозапуск, свойства сервера, установка");
        settingsMenu.addActionListener(e -> settingsPopup().show(settingsMenu, 0, settingsMenu.getHeight()));
        players.setIcon(Icons.of(Icons.Kind.PLAY, Theme.MUTED));
        players.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        players.setToolTipText("Клик — что сделать с игроком");
        players.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                playersPopup().show(players, 0, players.getHeight());
            }
        });
        serverButtons.add(worldMenu);
        serverButtons.add(pluginMenu);
        serverButtons.add(settingsMenu);
        serverButtons.add(Box.createHorizontalStrut(14));
        serverButtons.add(players);
        serverButtons.add(Box.createHorizontalStrut(10));
        serverButtons.add(serverInfo);
        var mainRow = Ui.transparent(new BorderLayout(12, 0));
        mainRow.add(buttons, BorderLayout.WEST);
        mainRow.add(secondary, BorderLayout.EAST);
        var allButtons = Ui.transparent(new BorderLayout(0, 10));
        allButtons.setBorder(BorderFactory.createEmptyBorder(6, 0, 0, 0));
        allButtons.add(mainRow, BorderLayout.NORTH);
        var extra = Ui.transparent(null);
        extra.setLayout(new javax.swing.BoxLayout(extra, javax.swing.BoxLayout.Y_AXIS));
        zapretPanel = new ZapretPanel(worker);
        serverButtons.setAlignmentX(LEFT_ALIGNMENT);
        zapretPanel.setAlignmentX(LEFT_ALIGNMENT);
        extra.add(serverButtons);
        extra.add(zapretPanel);
        allButtons.add(extra, BorderLayout.SOUTH);
        head.add(allButtons, BorderLayout.SOUTH);

        start.addActionListener(e -> act(ManagedProcess::start));
        stop.addActionListener(e -> act(ManagedProcess::stop));
        restart.addActionListener(e -> act(ManagedProcess::restart));
        edit.addActionListener(e -> {
            if (process != null) {
                onEdit.accept(process);
            }
        });

        note.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.alpha(Theme.ERROR, 90)),
                BorderFactory.createEmptyBorder(8, 12, 8, 12)));
        note.setOpaque(true);
        note.setBackground(new java.awt.Color(0x24, 0x10, 0x13));

        var top = Ui.transparent(null);
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        head.setAlignmentX(LEFT_ALIGNMENT);
        note.setAlignmentX(LEFT_ALIGNMENT);
        top.add(head);
        top.add(Box.createVerticalStrut(10));
        top.add(note);
        top.add(installBanner());
        top.add(doctorBanner());

        // Панель консоли: фильтр, уровни, очистка
        filter.putClientProperty("JTextField.placeholderText", "Фильтр по тексту…");
        filter.putClientProperty("JTextField.showClearButton", true);
        filter.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                console.setFilter(filter.getText());
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                console.setFilter(filter.getText());
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                console.setFilter(filter.getText());
            }
        });

        var levels = Ui.transparent(new FlowLayout(FlowLayout.LEFT, 0, 0));
        var group = new ButtonGroup();

        for (var level : ConsoleView.Level.values()) {
            var toggle = new JToggleButton(switch (level) {
                case ALL -> "Всё";
                case WARN -> "Предупреждения";
                case ERROR -> "Ошибки";
            });
            toggle.putClientProperty("JButton.buttonType", "roundRect");
            toggle.setSelected(level == ConsoleView.Level.ALL);
            toggle.addActionListener(e -> console.setLevel(level));
            Ui.hand(toggle);
            group.add(toggle);
            levels.add(toggle);
        }

        var clear = Ui.ghost("Очистить");
        clear.addActionListener(e -> {
            if (process != null) {
                process.log().clear();
                console.clear();
            }
        });

        var bar = Ui.transparent(new BorderLayout(10, 0));
        bar.add(filter, BorderLayout.CENTER);
        var right = Ui.transparent(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.add(levels);
        right.add(clear);
        bar.add(right, BorderLayout.EAST);

        // Строка ввода: серверу — команды и чат, ботам — сообщения в их чат
        commandLine.setFont(Theme.mono.deriveFont(13.5f));
        commandLine.setBorder(BorderFactory.createEmptyBorder(6, 4, 6, 4));
        commandLine.setOpaque(false);
        commandLine.addActionListener(e -> submit());
        var prompt = Ui.label("›", Theme.mono.deriveFont(Font.BOLD, 18f), Theme.ACCENT);
        var send = Ui.button("Отправить");
        send.addActionListener(e -> submit());

        var inputRow = Ui.transparent(new BorderLayout(8, 0));
        inputRow.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.LINE),
                BorderFactory.createEmptyBorder(8, 12, 4, 8)));
        inputRow.add(prompt, BorderLayout.WEST);
        inputRow.add(commandLine, BorderLayout.CENTER);
        inputRow.add(send, BorderLayout.EAST);

        var hintRow = Ui.transparent(new BorderLayout());
        hintRow.setBorder(BorderFactory.createEmptyBorder(0, 14, 8, 12));
        hintRow.add(inputHint, BorderLayout.CENTER);

        var inputBlock = Ui.transparent(new BorderLayout());
        inputBlock.add(inputRow, BorderLayout.CENTER);
        inputBlock.add(hintRow, BorderLayout.SOUTH);

        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.LINE),
                BorderFactory.createEmptyBorder(10, 12, 10, 12)));
        console.frameless();

        // Консоль, её панель и строка ввода — одна карточка
        var consoleCard = new Ui.Card(new BorderLayout(), new java.awt.Color(0x05, 0x07, 0x06, 235));
        consoleCard.setBorder(BorderFactory.createLineBorder(Theme.LINE));
        consoleCard.add(bar, BorderLayout.NORTH);
        consoleCard.add(console, BorderLayout.CENTER);
        consoleCard.add(inputBlock, BorderLayout.SOUTH);

        var body = Ui.transparent(new BorderLayout());
        body.add(consoleCard, BorderLayout.CENTER);

        add(top, BorderLayout.NORTH);
        add(body, BorderLayout.CENTER);
    }

    /** Папка процесса в Проводнике; нет её ещё — заводим. */
    private void openFolder() {
        if (process == null) {
            return;
        }

        var folder = process.workdir();

        try {
            java.nio.file.Files.createDirectories(folder);

            if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                new ProcessBuilder("explorer.exe", folder.toString()).start();
            } else {
                java.awt.Desktop.getDesktop().open(folder.toFile());
            }
        } catch (java.io.IOException | RuntimeException e) {
            javax.swing.JOptionPane.showMessageDialog(this, "Папка не открылась: " + e.getMessage()
                    + "\n" + folder, Virus.NAME, javax.swing.JOptionPane.WARNING_MESSAGE);
        }
    }

    /** Что это за процесс — от этого зависит, куда уходит набранное. */
    private enum Kind { SERVER, PARODY, BOT, OTHER }

    private Kind kind() {
        var spec = process.spec();

        if (ServerTools.isServer(spec)) {
            return Kind.SERVER;
        }

        if (spec.command().stream().anyMatch(part -> part.toLowerCase().endsWith(Projects.BOT_JAR))) {
            return spec.command().contains("--parody-only") ? Kind.PARODY : Kind.BOT;
        }

        return Kind.OTHER;
    }

    private void showInputHint() {
        var kind = kind();
        inputHint.setText(switch (kind) {
            case SERVER -> "Команда серверу (op Steve). Русский текст уходит в чат игры, «/» в начале — точно команда.";
            case PARODY -> "Сообщение уйдёт в группу Telegram от имени бота. stop — остановить процесс.";
            case BOT -> "Сообщение уйдёт в канал Discord и, если мост включён, в группу Telegram. stop — остановить.";
            case OTHER -> "Строка уходит процессу, как если бы её набрали в его окне.";
        });
        commandLine.putClientProperty("JTextField.placeholderText", switch (kind) {
            case SERVER -> "Команда или сообщение в чат игры…";
            case PARODY, BOT -> "Сообщение в чат…";
            case OTHER -> "Ввод для процесса…";
        });
        commandLine.repaint();
    }

    /** Есть ли в строке русские буквы — тогда у сервера это сообщение, а не команда. */
    static boolean hasCyrillic(String text) {
        return text.codePoints().anyMatch(c -> Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC);
    }

    /** Что на самом деле отправить серверу. */
    static String forServer(String text) {
        if (text.startsWith("/")) {
            return text.substring(1);
        }

        return hasCyrillic(text) ? "say " + text : text;
    }

    private void submit() {
        var text = commandLine.getText().strip();

        if (process == null || text.isEmpty()) {
            return;
        }

        var line = kind() == Kind.SERVER ? forServer(text) : text;

        if (process.send(line)) {
            commandLine.setText("");
        } else {
            Toolkit.getDefaultToolkit().beep();
            notice("Процесс не запущен — отправлять некому.");
        }
    }

    /** Остановить сервер, сделать дело, запустить снова. Дело — на рабочем потоке. */
    private void withServerStopped(String doing, boolean startAfter, Task task) {
        var target = process;

        if (target == null) {
            return;
        }

        worker.submit(() -> {
            var wasRunning = target.state() == ManagedProcess.State.RUNNING
                    || target.state() == ManagedProcess.State.WAITING;
            target.stop();

            if (!target.waitExit(150_000)) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this,
                        "Сервер не остановился — " + doing + " не сделано.", Virus.NAME, JOptionPane.WARNING_MESSAGE));
                return;
            }

            try {
                var result = task.run(target.workdir());
                SwingUtilities.invokeLater(() -> notice(result));
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this,
                        doing + " не удалось: " + e.getMessage(), Virus.NAME, JOptionPane.ERROR_MESSAGE));
            }

            if (startAfter || wasRunning) {
                target.start();
            }
        });
    }

    private interface Task {
        String run(java.nio.file.Path folder) throws Exception;
    }

    private void notice(String text) {
        if (process != null) {
            process.log().add(java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                    + " [V.I.R.U.S.] ▸ " + text);
        }
    }

    private void recreateWorld() {
        if (process == null) {
            return;
        }

        var level = ServerTools.levelName(process.workdir());

        if (JOptionPane.showConfirmDialog(this, "<html>Удалить мир <b>" + ConfigPage.escape(level)
                        + "</b> со всеми измерениями — обычным, адом и краем?<br>Сервер остановится и создаст новые."
                        + "<br><br>Перед удалением сохраню снимок — вернуть его можно кнопкой «Откатить мир».</html>",
                Virus.NAME, JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) {
            return;
        }

        withServerStopped("пересоздание мира", true, folder -> {
            var snapshot = WorldSnapshots.take(folder, "new-world");
            return "Удалено измерений: " + ServerTools.deleteWorlds(folder) + " — сервер создаёт новый мир."
                    + (snapshot == null ? "" : " Снимок старого: " + snapshot.getFileName() + ".");
        });
    }

    /** Выбрать снимок и вернуть мир из него. */
    private void rollbackWorld() {
        if (process == null) {
            return;
        }

        var snapshots = WorldSnapshots.list(process.workdir());

        if (snapshots.isEmpty()) {
            JOptionPane.showMessageDialog(this, "<html>Снимков пока нет.<br>V.I.R.U.S. делает их сам перед "
                    + "«Пересоздать мир» и перед заменой плагина.</html>", Virus.NAME, JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        var titles = snapshots.stream().map(WorldSnapshots::title).toArray(String[]::new);
        var chosen = (String) JOptionPane.showInputDialog(this,
                "Какой мир вернуть? Нынешний будет заменён (перед этим снимется и он).", Virus.NAME,
                JOptionPane.QUESTION_MESSAGE, null, titles, titles[0]);

        if (chosen == null) {
            return;
        }

        var zip = snapshots.get(java.util.Arrays.asList(titles).indexOf(chosen));
        withServerStopped("откат мира", true, folder -> {
            var current = WorldSnapshots.take(folder, "rollback");
            WorldSnapshots.restore(folder, zip);
            return "Мир возвращён из снимка " + WorldSnapshots.title(zip) + "."
                    + (current == null ? "" : " Тот, что был, тоже сохранён.");
        });
    }

    private void replacePlugin() {
        if (process == null) {
            return;
        }

        var picked = NativeFiles.open(this, "Новая сборка плагина", "plugin-jar", false, "jar");

        if (picked.isEmpty()) {
            return;
        }

        var chosen = picked.getFirst();

        withServerStopped("замена плагина", false, folder -> {
            // Плагин с ошибкой может испортить мир — раз в полчаса снимаем его перед заменой
            if (!WorldSnapshots.recent(folder, 30 * 60_000L)) {
                WorldSnapshots.take(folder, "plugin");
            }

            var removed = ServerTools.replacePlugin(folder, chosen);
            return "Плагин заменён на " + chosen.getFileName()
                    + (removed.isEmpty() ? "" : " (убран " + String.join(", ", removed) + ")") + ".";
        });
    }

    // --- сервер Minecraft: меню, игроки, установка ------------------------------------

    void servers(java.util.function.Function<ManagedProcess, ServerCare> cares, SpecSaver saver, java.nio.file.Path home) {
        this.cares = cares;
        this.saver = saver;
        this.home = home;
    }

    private ServerCare care() {
        return process == null ? null : cares.apply(process);
    }

    private static javax.swing.JMenuItem item(String text, Runnable action) {
        var item = new javax.swing.JMenuItem(text);
        item.addActionListener(e -> action.run());
        return item;
    }

    private javax.swing.JPopupMenu worldPopup() {
        var menu = new javax.swing.JPopupMenu();
        menu.add(item("Снимок сейчас", this::snapshotNow)).setToolTipText(
                "Сложить мир в архив — работающий сервер не останавливается");
        menu.add(item("Откатить к снимку…", this::rollbackWorld));
        var auto = new javax.swing.JMenu("Автоснимки");
        var group = new ButtonGroup();
        var care = care();
        var current = care == null ? 0 : care.backupHours();

        for (var hours : ServerCare.BACKUP_HOURS) {
            var choice = new javax.swing.JRadioButtonMenuItem(hours == 0 ? "выключены" : "каждые " + hours + " ч",
                    hours == current);
            choice.addActionListener(e -> {
                if (care != null) {
                    care.backupHours(hours);
                    notice(hours == 0 ? "Автоснимки выключены."
                            : "Автоснимки: раз в " + hours + " ч, пока сервер работает. Хранятся последние "
                            + WorldSnapshots.KEEP + ".");
                }
            });
            group.add(choice);
            auto.add(choice);
        }

        menu.add(auto);
        menu.addSeparator();
        menu.add(item("Пересоздать мир…", this::recreateWorld));
        menu.add(item("Папка снимков", () -> openPath(WorldSnapshots.folder(process.workdir()))));
        return menu;
    }

    private javax.swing.JPopupMenu pluginPopup() {
        var menu = new javax.swing.JPopupMenu();
        menu.add(item("Заменить jar…", this::replacePlugin));
        menu.add(item("Скачать свежий с GitHub", this::pluginFromGithub));
        var care = care();
        var github = new javax.swing.JCheckBoxMenuItem("Брать с GitHub перед каждым запуском",
                care != null && care.githubPlugin());
        github.addActionListener(e -> {
            if (care == null) {
                return;
            }

            if (github.isSelected() && !ServerCloud.hasPluginToken(process.workdir())) {
                JOptionPane.showMessageDialog(this, "<html>Нужен токен GitHub с доступом к релизам "
                        + ServerCloud.PLUGIN_REPO + ".<br>Положи его в файл <b>" + ServerCloud.PLUGIN_TOKEN
                        + "</b> в папке сервера (кнопка «Файлы») — тот же, что читает start.bat.</html>",
                        Virus.NAME, JOptionPane.INFORMATION_MESSAGE);
                github.setSelected(false);
                return;
            }

            care.githubPlugin(github.isSelected());
            notice(github.isSelected() ? "Перед каждым запуском сервер возьмёт свежую сборку плагина с GitHub."
                    : "Плагин с GitHub больше не берётся.");
        });
        menu.add(github);
        var watch = process == null ? null : watches.apply(process);
        var build = new javax.swing.JCheckBoxMenuItem("Ставить новые сборки из папки сборки…",
                watch != null && watch.chosen() != null);
        build.setToolTipText(autoLabel.getToolTipText());
        build.addActionListener(e -> toggleAutoDeploy(build.isSelected()));
        menu.add(build);
        return menu;
    }

    private javax.swing.JPopupMenu settingsPopup() {
        var menu = new javax.swing.JPopupMenu();
        var spec = process.spec();
        var memory = new javax.swing.JMenu("Память");
        var group = new ButtonGroup();
        var current = ServerTools.memory(spec);

        for (var gb : new int[] { 2, 3, 4, 6, 8, 12 }) {
            var choice = new javax.swing.JRadioButtonMenuItem(gb + " ГБ", gb == current);
            choice.addActionListener(e -> saveSpec(ServerTools.withMemory(process.spec(), gb),
                    "Памяти серверу: " + gb + " ГБ — со следующего запуска."));
            group.add(choice);
            memory.add(choice);
        }

        menu.add(memory);
        var autostart = new javax.swing.JCheckBoxMenuItem("Запускать вместе с V.I.R.U.S.", spec.autostart());
        autostart.addActionListener(e -> {
            var now = process.spec();
            saveSpec(new ProcessSpec(now.id(), now.name(), now.command(), now.workdir(), autostart.isSelected(),
                    now.restart(), now.supervised()), autostart.isSelected()
                    ? "Сервер будет запускаться вместе с V.I.R.U.S. и работать в фоне." : "Сервер запускается только руками.");
        });
        menu.add(autostart);
        var restartOnCrash = new javax.swing.JCheckBoxMenuItem("Поднимать после падения", spec.restart());
        restartOnCrash.addActionListener(e -> {
            var now = process.spec();
            saveSpec(new ProcessSpec(now.id(), now.name(), now.command(), now.workdir(), now.autostart(),
                    restartOnCrash.isSelected(), now.supervised()), restartOnCrash.isSelected()
                    ? "Упавший сервер поднимется сам." : "Упавший сервер останется остановленным.");
        });
        menu.add(restartOnCrash);
        menu.add(item("Свойства сервера…", this::editProperties));
        menu.addSeparator();
        var installed = ServerTools.installed(process.workdir());
        menu.add(item(installed ? "Переустановить сервер VirusSwords…" : "Установить сервер VirusSwords…", this::install));
        menu.add(item("Команда запуска…", () -> onEditProcess.accept(process)));
        return menu;
    }

    private java.util.function.Consumer<ManagedProcess> onEditProcess = p -> { };

    private javax.swing.JPopupMenu playersPopup() {
        var menu = new javax.swing.JPopupMenu();
        var care = care();
        var online = care == null ? java.util.List.<String>of() : care.online();

        if (online.isEmpty()) {
            var none = new javax.swing.JMenuItem(process.state() == ManagedProcess.State.RUNNING
                    ? "В игре никого" : "Сервер не запущен");
            none.setEnabled(false);
            menu.add(none);
            return menu;
        }

        for (var name : online) {
            var sub = new javax.swing.JMenu(name);
            sub.add(item("Дать оператора", () -> command("op " + name)));
            sub.add(item("Снять оператора", () -> command("deop " + name)));
            sub.addSeparator();
            sub.add(item("Творческий режим", () -> command("gamemode creative " + name)));
            sub.add(item("Выживание", () -> command("gamemode survival " + name)));
            sub.add(item("Наблюдатель", () -> command("gamemode spectator " + name)));
            sub.addSeparator();
            sub.add(item("Выгнать", () -> command("kick " + name)));
            sub.add(item("Забанить…", () -> {
                if (JOptionPane.showConfirmDialog(this, "Забанить " + name + "?", Virus.NAME,
                        JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
                    command("ban " + name);
                }
            }));
            menu.add(sub);
        }

        return menu;
    }

    private void command(String line) {
        if (process == null || !process.send(line)) {
            Toolkit.getDefaultToolkit().beep();
            notice("Сервер не запущен — команду отдать некому.");
        }
    }

    private void saveSpec(ProcessSpec spec, String done) {
        try {
            saver.save(spec);
            notice(done);
            refresh();
        } catch (java.io.IOException | RuntimeException e) {
            JOptionPane.showMessageDialog(this, "Не сохранилось: " + e.getMessage(), Virus.NAME, JOptionPane.ERROR_MESSAGE);
        }
    }

    private void openPath(java.nio.file.Path folder) {
        try {
            java.nio.file.Files.createDirectories(folder);

            if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                new ProcessBuilder("explorer.exe", folder.toString()).start();
            } else {
                java.awt.Desktop.getDesktop().open(folder.toFile());
            }
        } catch (java.io.IOException | RuntimeException e) {
            JOptionPane.showMessageDialog(this, "Папка не открылась: " + e.getMessage() + "\n" + folder, Virus.NAME,
                    JOptionPane.WARNING_MESSAGE);
        }
    }

    /** Снимок мира прямо сейчас: работающий сервер не останавливается. */
    private void snapshotNow() {
        var care = care();

        if (care == null) {
            return;
        }

        notice("Снимаю мир…");
        worker.submit(() -> {
            try {
                var zip = care.snapshot("manual");
                SwingUtilities.invokeLater(() -> notice(zip == null ? "Мира ещё нет — снимать нечего."
                        : "Снимок готов: " + WorldSnapshots.title(zip) + " (" + size(zip) + ")."));
            } catch (java.io.IOException e) {
                SwingUtilities.invokeLater(() -> notice("Снимок не сделан: " + e.getMessage()));
            }
        });
    }

    private static String size(java.nio.file.Path file) {
        try {
            return human(java.nio.file.Files.size(file));
        } catch (java.io.IOException e) {
            return "?";
        }
    }

    static String human(long bytes) {
        if (bytes < 1024 * 1024) {
            return Math.max(1, bytes / 1024) + " КБ";
        }

        if (bytes < 1024L * 1024 * 1024) {
            return bytes / (1024 * 1024) + " МБ";
        }

        return String.format(java.util.Locale.ROOT, "%.1f ГБ", bytes / (1024.0 * 1024 * 1024)).replace('.', ',');
    }

    private void pluginFromGithub() {
        var care = care();

        if (care == null) {
            return;
        }

        if (!ServerCloud.hasPluginToken(process.workdir())) {
            JOptionPane.showMessageDialog(this, "<html>Нужен токен GitHub с доступом к релизам " + ServerCloud.PLUGIN_REPO
                    + ".<br>Положи его в файл <b>" + ServerCloud.PLUGIN_TOKEN + "</b> в папке сервера (кнопка «Файлы»).</html>",
                    Virus.NAME, JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        withServerStopped("обновление плагина", false, folder -> {
            var result = care.updatePlugin();
            return result == null ? "На сервере уже последняя сборка плагина." : result;
        });
    }

    /**
     * Поставить сервер VirusSwords из облака: архив server.zip из релиза
     * server-files. Нынешний мир удаляется без снимка — он тестовый; плагины и
     * их настройки остаются. Команда запуска — как на Linux: флаги Aikar.
     */
    private void install() {
        if (process == null) {
            return;
        }

        var again = ServerTools.installed(process.workdir());

        if (JOptionPane.showConfirmDialog(this, "<html><b>" + (again ? "Переустановить" : "Установить")
                        + " сервер VirusSwords?</b><br><br>Скачаю его с GitHub (Paper, настройки, операторы) и положу в папку сервера."
                        + "<br>Нынешний мир удалится <b>без снимка</b> — он тестовый, сервер создаст новый."
                        + "<br>Плагины и их настройки останутся. Сервер остановится и запустится снова, если работал.</html>",
                Virus.NAME, JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE) != JOptionPane.OK_OPTION) {
            return;
        }

        var care = care();
        var target = process;
        withServerStopped("установка сервера", false, folder -> {
            var zip = folder.resolve(".virus-download").resolve(ServerCloud.SERVER_ASSET);
            ServerCloud.server(home, zip);
            int count;

            try {
                count = ServerTools.install(folder, zip, true);
            } finally {
                java.nio.file.Files.deleteIfExists(zip);
            }

            var now = target.spec();
            var gb = Math.max(4, ServerTools.memory(now));
            var name = now.name().equals("Тестовый сервер") ? "Сервер VirusSwords" : now.name();
            var tuned = new ProcessSpec(now.id(), name, ServerTools.tunedCommand(gb), now.workdir(), now.autostart(), true,
                    true);
            SwingUtilities.invokeAndWait(() -> {
                try {
                    saver.save(tuned);
                } catch (java.io.IOException e) {
                    notice("Команда запуска не сохранилась: " + e.getMessage());
                }
            });
            var plugin = "";

            if (care != null && ServerCloud.hasPluginToken(folder)) {
                try {
                    var result = care.updatePlugin();
                    plugin = result == null ? " Плагин уже свежий." : " " + result;
                } catch (java.io.IOException e) {
                    plugin = " Плагин с GitHub не скачался: " + e.getMessage() + ".";
                }
            }

            return "Сервер VirusSwords установлен: " + count + " файлов, память " + gb + " ГБ, мир будет новым." + plugin;
        });
    }

    /** Самое нужное из server.properties — формой. */
    private void editProperties() {
        if (process == null) {
            return;
        }

        var folder = process.workdir();
        var props = ServerTools.properties(folder);
        var motd = new JTextField(props.getOrDefault("motd", "A Minecraft Server"), 28);
        var maxPlayers = new javax.swing.JSpinner(new javax.swing.SpinnerNumberModel(
                parse(props.get("max-players"), 20), 1, 500, 1));
        var view = new javax.swing.JSpinner(new javax.swing.SpinnerNumberModel(
                parse(props.get("view-distance"), 10), 2, 32, 1));
        var difficulty = new javax.swing.JComboBox<>(new String[] { "peaceful", "easy", "normal", "hard" });
        difficulty.setSelectedItem(props.getOrDefault("difficulty", "easy"));
        var gamemode = new javax.swing.JComboBox<>(new String[] { "survival", "creative", "adventure", "spectator" });
        gamemode.setSelectedItem(props.getOrDefault("gamemode", "survival"));
        var pvp = new javax.swing.JCheckBox("PvP", !"false".equals(props.get("pvp")));
        var whitelist = new javax.swing.JCheckBox("Только по белому списку", "true".equals(props.get("white-list")));
        var online = new javax.swing.JCheckBox("Только лицензия (online-mode)", !"false".equals(props.get("online-mode")));
        var port = new javax.swing.JSpinner(new javax.swing.SpinnerNumberModel(
                parse(props.get("server-port"), 25565), 1, 65535, 1));
        port.setEditor(new javax.swing.JSpinner.NumberEditor(port, "#"));

        var form = new javax.swing.JPanel(new java.awt.GridLayout(0, 2, 10, 8));
        form.add(new JLabel("Описание в списке серверов"));
        form.add(motd);
        form.add(new JLabel("Игроков максимум"));
        form.add(maxPlayers);
        form.add(new JLabel("Сложность"));
        form.add(difficulty);
        form.add(new JLabel("Режим новичков"));
        form.add(gamemode);
        form.add(new JLabel("Дальность прорисовки, чанков"));
        form.add(view);
        form.add(new JLabel("Порт"));
        form.add(port);
        form.add(pvp);
        form.add(whitelist);
        form.add(online);
        form.add(new JLabel(props.isEmpty() ? "Файла ещё нет — создам." : ""));

        if (JOptionPane.showConfirmDialog(this, form, "Свойства сервера", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) {
            return;
        }

        var changes = new java.util.LinkedHashMap<String, String>();
        changes.put("motd", motd.getText().strip());
        changes.put("max-players", String.valueOf(maxPlayers.getValue()));
        changes.put("difficulty", String.valueOf(difficulty.getSelectedItem()));
        changes.put("gamemode", String.valueOf(gamemode.getSelectedItem()));
        changes.put("view-distance", String.valueOf(view.getValue()));
        changes.put("server-port", String.valueOf(port.getValue()));
        changes.put("pvp", String.valueOf(pvp.isSelected()));
        changes.put("white-list", String.valueOf(whitelist.isSelected()));
        changes.put("online-mode", String.valueOf(online.isSelected()));

        try {
            ServerTools.setProperties(folder, changes);
        } catch (java.io.IOException e) {
            JOptionPane.showMessageDialog(this, "Не сохранилось: " + e.getMessage(), Virus.NAME, JOptionPane.ERROR_MESSAGE);
            return;
        }

        var running = process.state() == ManagedProcess.State.RUNNING;

        if (running && JOptionPane.showConfirmDialog(this, "Свойства сохранены. Перезапустить сервер, чтобы они применились?",
                Virus.NAME, JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
            act(ManagedProcess::restart);
        }

        notice("Свойства сервера сохранены" + (running ? "." : " — применятся при запуске."));
    }

    private static int parse(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private javax.swing.JComponent installBanner() {
        var title = Ui.label("Сервер VirusSwords ещё не установлен", Theme.ui.deriveFont(Font.BOLD, 14f), Theme.ACCENT);
        var text = Ui.muted("Скачаю его с GitHub одной кнопкой. Нынешний мир тестовый — он удалится без снимка.", 13f);
        var go = Ui.primary("Установить");
        go.addActionListener(e -> install());
        var later = Ui.ghost("Не сейчас");
        later.addActionListener(e -> {
            installDismissed = true;
            installBanner.setVisible(false);
        });
        var texts = Ui.transparent(new BorderLayout(0, 4));
        texts.add(title, BorderLayout.NORTH);
        texts.add(text, BorderLayout.CENTER);
        var buttons = Ui.transparent(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(go);
        buttons.add(later);
        installBanner.setOpaque(true);
        installBanner.setBackground(new java.awt.Color(0x0C, 0x22, 0x18));
        installBanner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.alpha(Theme.ACCENT, 110)),
                BorderFactory.createEmptyBorder(10, 14, 10, 14)));
        installBanner.add(texts, BorderLayout.CENTER);
        installBanner.add(buttons, BorderLayout.EAST);
        installBanner.setVisible(false);
        var wrap = Ui.transparent(new BorderLayout());
        wrap.setBorder(BorderFactory.createEmptyBorder(10, 0, 0, 0));
        wrap.add(installBanner, BorderLayout.CENTER);
        wrap.setAlignmentX(LEFT_ALIGNMENT);
        return wrap;
    }

    /** Строка сервера: кто в игре, память, размер мира. */
    private void refreshServer(boolean server) {
        installBanner.setVisible(server && !installDismissed && !ServerTools.installed(process.workdir()));
        edit.setVisible(!server);

        if (!server) {
            return;
        }

        var care = care();
        var online = care == null ? java.util.List.<String>of() : care.online();
        var running = process.state() == ManagedProcess.State.RUNNING;
        players.setText(!running ? "сервер не запущен" : online.isEmpty() ? "в игре никого"
                : "в игре " + online.size() + ": " + String.join(", ", online));
        var parts = new java.util.ArrayList<String>();
        var gb = ServerTools.memory(process.spec());

        if (gb > 0) {
            parts.add("память " + gb + " ГБ");
        }

        if (worldBytes > 0) {
            parts.add("мир " + human(worldBytes));
        }

        if (care != null && care.backupHours() > 0) {
            parts.add("автоснимки " + care.backupHours() + " ч");
        }

        if (care != null && care.busy()) {
            parts.add("снимаю мир…");
        }

        serverInfo.setText(String.join("  ·  ", parts));
        var now = System.currentTimeMillis();

        if (now - worldCountedAt > 30_000) {
            worldCountedAt = now;
            var folder = process.workdir();
            worker.submit(() -> worldBytes = ServerTools.worldSize(folder));
        }
    }

    private javax.swing.JComponent doctorBanner() {
        doctorAdvice.setLineWrap(true);
        doctorAdvice.setWrapStyleWord(true);
        doctorAdvice.setEditable(false);
        doctorAdvice.setFocusable(false);
        doctorAdvice.setOpaque(false);
        doctorAdvice.setBorder(null);
        doctorAdvice.setFont(Theme.ui.deriveFont(13f));
        doctorAdvice.setForeground(Theme.TEXT);

        doctorAction.addActionListener(e -> cure.accept(doctorActionId));
        doctorDismiss.setToolTipText("Скрыть, пока поломка не повторится");
        doctorDismiss.addActionListener(e -> {
            var doctor = process == null ? null : doctors.apply(process);

            if (doctor != null) {
                doctor.clear();
            }

            showDoctor();
        });

        var texts = Ui.transparent(new BorderLayout(0, 4));
        texts.add(doctorTitle, BorderLayout.NORTH);
        texts.add(doctorAdvice, BorderLayout.CENTER);
        var buttons = Ui.transparent(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(doctorAction);
        buttons.add(doctorDismiss);

        doctorBanner.setOpaque(true);
        doctorBanner.setBackground(new java.awt.Color(0x26, 0x1D, 0x0E));
        doctorBanner.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.alpha(Theme.WARN, 110)),
                BorderFactory.createEmptyBorder(10, 14, 10, 14)));
        doctorBanner.add(texts, BorderLayout.CENTER);
        doctorBanner.add(buttons, BorderLayout.EAST);
        doctorBanner.setAlignmentX(LEFT_ALIGNMENT);
        doctorBanner.setVisible(false);

        var wrap = Ui.transparent(new BorderLayout());
        wrap.setBorder(BorderFactory.createEmptyBorder(10, 0, 0, 0));
        wrap.add(doctorBanner, BorderLayout.CENTER);
        wrap.setAlignmentX(LEFT_ALIGNMENT);
        return wrap;
    }

    void doctors(java.util.function.Function<ManagedProcess, Doctor> doctors, Consumer<String> cure) {
        this.doctors = doctors;
        this.cure = cure;
    }

    private void showDoctor() {
        var doctor = process == null ? null : doctors.apply(process);
        var issues = doctor == null ? java.util.List.<Doctor.Issue>of() : doctor.active(System.currentTimeMillis());

        if (issues.isEmpty()) {
            doctorBanner.setVisible(false);
            return;
        }

        var issue = issues.getFirst();
        doctorTitle.setText(issue.title() + (issues.size() > 1 ? "  (и ещё " + (issues.size() - 1) + ")" : ""));
        doctorAdvice.setText(issue.advice());
        doctorActionId = issue.action();
        doctorAction.setText(issue.action().startsWith("config:") ? "Открыть настройку"
                : issue.action().equals("duplicates") ? "Убрать дубли"
                : issue.action().equals("ollama") ? "Запустить Ollama" : "");
        doctorAction.setVisible(!issue.action().isEmpty());
        doctorBanner.setVisible(true);
    }

    void watches(java.util.function.Function<ManagedProcess, PluginWatch> watches) {
        this.watches = watches;
    }

    private void showAutoDeploy() {
        var watch = process == null ? null : watches.apply(process);

        if (watch == null) {
            return;
        }

        var jar = watch.chosen();
        autoDeploy.setOn(jar != null);
        autoLabel.setText(jar == null ? "автообновление из сборки"
                : watch.deploying() ? "ставлю новую сборку…"
                : "слежу: " + jar.getParent().getFileName() + "/" + PluginWatch.base(jar) + "-*.jar");
        autoLabel.setToolTipText(jar == null ? null : jar.getParent().toString());
    }

    private void toggleAutoDeploy(boolean on) {
        var watch = process == null ? null : watches.apply(process);

        if (watch == null) {
            return;
        }

        try {
            if (!on) {
                watch.off();
                notice("Автообновление плагина выключено.");
            } else {
                var picked = NativeFiles.open(this, "Любая сборка плагина в папке сборки (build/libs)",
                        "plugin-jar", false, "jar");

                if (picked.isEmpty()) {
                    autoDeploy.setOn(false);
                    return;
                }

                watch.watch(picked.getFirst());
                notice("Слежу за " + picked.getFirst().getParent() + ": новая сборка "
                        + PluginWatch.base(picked.getFirst()) + " — сервер перезапустится с ней сам.");
            }
        } catch (java.io.IOException e) {
            autoDeploy.setOn(!on);
            notice("Автообновление не переключилось: " + e.getMessage());
        }

        showAutoDeploy();
    }

    private void act(Consumer<ManagedProcess> action) {
        var target = process;

        if (target != null) {
            // Остановка ждёт процесс — окну ждать незачем
            worker.submit(() -> action.accept(target));
        }
    }

    void show(ManagedProcess process) {
        if (this.process != process) {
            this.process = process;
            seq = 0;
            worldBytes = -1;
            worldCountedAt = 0;
            filter.setText("");
            var all = process.log().since(0);
            console.replace(all);
            seq = all.isEmpty() ? 0 : all.getLast().seq();
        }

        refresh();
    }

    ManagedProcess process() {
        return process;
    }

    /** Свежие строки консоли — зовётся по таймеру. */
    void pollLog() {
        if (process == null) {
            return;
        }

        var fresh = process.log().since(seq);

        if (!fresh.isEmpty()) {
            // Номер не растёт — консоль очищали или процесс новый: показываем заново
            if (fresh.getFirst().seq() <= seq) {
                console.replace(fresh);
            } else {
                console.append(fresh);
            }

            seq = fresh.getLast().seq();
        }
    }

    void refresh() {
        if (process == null) {
            return;
        }

        var json = process.toJson();
        var state = process.state();

        title.setText(process.spec().name());
        showInputHint();
        var server = ServerTools.isServer(process.spec());
        serverButtons.setVisible(server);
        refreshServer(server);
        var isZapret = Zapret.ID.equals(process.spec().id());

        if (isZapret && !zapretPanel.isVisible() || isZapret && this.zapretFor != process) {
            zapretPanel.bind(process.workdir().getParent());
            zapretFor = process;
        }

        zapretPanel.setVisible(isZapret);
        showAutoDeploy();
        showDoctor();
        badge.set(STATE_NAMES.get(state), Ui.Dot.color(state));

        var parts = new java.util.ArrayList<String>();

        if (json.get("pid") != null) {
            parts.add("pid " + json.get("pid"));
        }

        if (state == ManagedProcess.State.RUNNING && json.get("startedAt") instanceof Long since) {
            parts.add("работает " + uptime(since));
        }

        if ((int) json.get("restarts") > 0) {
            parts.add("перезапусков: " + json.get("restarts"));
        }

        if (json.get("exitCode") != null && state != ManagedProcess.State.RUNNING) {
            parts.add("код выхода " + json.get("exitCode"));
        }

        // У сервера команда с флагами Java длинная — хватит имени jar; целиком она в подсказке
        if (server) {
            var jar = ServerTools.serverJar(process.workdir());
            parts.add(jar == null ? "jar сервера не найден" : jar.getFileName().toString());
        } else {
            parts.add(String.valueOf(json.get("commandLine")));
        }
        meta.setText(String.join("   ·   ", parts));
        meta.setToolTipText(String.valueOf(json.get("commandLine")));

        var text = String.valueOf(json.get("note"));
        note.setText(text);
        note.setVisible(!text.isBlank() && state != ManagedProcess.State.RUNNING);

        var running = state == ManagedProcess.State.RUNNING;
        start.setEnabled(!running && state != ManagedProcess.State.STOPPING);
        stop.setEnabled(running || state == ManagedProcess.State.WAITING);
        restart.setEnabled(running);
    }

    static String uptime(long since) {
        var s = Math.max(0, (System.currentTimeMillis() - since) / 1000);
        var d = s / 86400;
        s -= d * 86400;
        var h = s / 3600;
        s -= h * 3600;
        var m = s / 60;
        s -= m * 60;

        if (d > 0) {
            return d + " д " + h + " ч";
        }
        if (h > 0) {
            return h + " ч " + m + " мин";
        }
        if (m > 0) {
            return m + " мин";
        }
        return s + " с";
    }
}
