package ru.virus.manager;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Журнал самого V.I.R.U.S.: logs/virus.log. Без него (javaw без консоли) всё,
 * что V.I.R.U.S. говорит о себе, пропадало — и нельзя было понять, почему он
 * исчез или завис. Сюда же — необработанные ошибки и снимок потоков, если
 * окно перестало отвечать.
 */
final class VirusLog {

    static final String FILE = "virus.log";
    /** Больше — старый журнал уходит в virus.log.1. */
    static final long MAX = 5L * 1024 * 1024;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private VirusLog() {
    }

    static void start(Path home) {
        try {
            var folder = home.resolve("logs");
            Files.createDirectories(folder);
            var file = folder.resolve(FILE);

            if (Files.isRegularFile(file) && Files.size(file) > MAX) {
                Files.move(file, folder.resolve(FILE + ".1"), StandardCopyOption.REPLACE_EXISTING);
            }

            var out = new FileOutputStream(file.toFile(), true);
            System.setOut(tee(System.out, out));
            System.setErr(tee(System.err, out));
            System.out.println();
            System.out.println("==== " + LocalDateTime.now().format(TIME) + " · процесс " + ProcessHandle.current().pid() + " ====");
        } catch (IOException e) {
            // без журнала тоже работаем
        }

        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            System.err.println("[" + LocalDateTime.now().format(TIME) + "] Необработанная ошибка в потоке " + thread.getName() + ":");
            error.printStackTrace();
        });
    }

    /** Строки — и в прежний вывод (консоль, если есть), и в файл, с временем в начале. */
    private static PrintStream tee(PrintStream console, OutputStream file) {
        var both = new OutputStream() {
            private boolean lineStart = true;

            @Override
            public synchronized void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
                console.write(bytes, offset, length);

                for (var i = offset; i < offset + length; i++) {
                    if (lineStart) {
                        file.write(("[" + LocalDateTime.now().format(TIME) + "] ").getBytes(StandardCharsets.UTF_8));
                        lineStart = false;
                    }

                    file.write(bytes[i]);

                    if (bytes[i] == '\n') {
                        lineStart = true;
                    }
                }
            }

            @Override
            public synchronized void flush() throws IOException {
                console.flush();
                file.flush();
            }
        };
        return new PrintStream(both, true, StandardCharsets.UTF_8);
    }

    /**
     * Сторож окна: раз в 5 секунд просит поток окна отметиться. Не отметился
     * полминуты — пишет снимок всех потоков в logs/virus-hang-….txt: по нему
     * видно, что именно встало.
     */
    static void watchWindowThread(Path home) {
        var last = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        var watcher = new Thread(() -> {
            var dumped = false;

            while (true) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                }

                javax.swing.SwingUtilities.invokeLater(() -> last.set(System.currentTimeMillis()));
                var silent = System.currentTimeMillis() - last.get();

                if (silent > 30_000 && !dumped) {
                    dumped = true;
                    System.err.println("[" + LocalDateTime.now().format(TIME) + "] Окно не отвечает " + silent / 1000
                            + " с — снимок потоков в logs.");
                    dump(home);
                } else if (silent < 10_000 && dumped) {
                    dumped = false;
                    System.out.println("Окно снова отвечает.");
                }
            }
        }, "virus-window-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    static Path dump(Path home) {
        var text = new StringBuilder();

        for (var info : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
            text.append(info.toString().stripTrailing());

            // ThreadInfo.toString обрезает стек на 8 строках — допишем остальное
            var stack = info.getStackTrace();

            for (var i = 8; i < stack.length; i++) {
                text.append("\n\tat ").append(stack[i]);
            }

            text.append("\n\n");
        }

        try {
            var file = home.resolve("logs").resolve("virus-hang-"
                    + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".txt");
            Files.writeString(file, text, StandardCharsets.UTF_8);
            return file;
        } catch (IOException e) {
            return null;
        }
    }
}
