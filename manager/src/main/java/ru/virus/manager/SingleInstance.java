package ru.virus.manager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Одна копия V.I.R.U.S. на компьютер.
 *
 * <p>Две копии запустили бы ботов дважды с одними токенами. Замок — файл
 * virus.lock в папке V.I.R.U.S.: Windows сама снимает его, когда процесс
 * умирает, как бы он ни умер (раньше замком был порт 7474, и его могли
 * держать осиротевшие процессы или резерв портов Windows — тогда V.I.R.U.S.
 * молча не запускался). Рядом, в virus.instance, — номер процесса и порт для
 * просьб «покажи окно».
 *
 * <p>Вторая копия просит первую показать окно и ждёт ответа «ok». Ответа нет —
 * первая зависла (окна и значка в трее не видно, а процесс есть): её
 * закрываем и запускаемся сами.
 */
final class SingleInstance {

    static final String LOCK = "virus.lock";
    static final String INFO = "virus.instance";
    private static final String SHOW = "show";
    private static final String OK = "ok";

    /** Запущена, но не отвечает, и закрыть её не вышло (например, она от администратора, а мы — нет). */
    static final class Stuck extends Exception {
        final long pid;

        Stuck(long pid, String message) {
            super(message);
            this.pid = pid;
        }
    }

    private final FileChannel channel;
    private final FileLock lock;
    private final ServerSocket socket;
    private final Path info;

    /** Что делать по просьбе «покажи окно»; пока окна нет — запоминаем просьбу. */
    private volatile Runnable show;
    private volatile boolean pending;

    private SingleInstance(FileChannel channel, FileLock lock, ServerSocket socket, Path info) {
        this.channel = channel;
        this.lock = lock;
        this.socket = socket;
        this.info = info;
        listen();
    }

    /**
     * @return замок, если мы первые; {@code null} — уже работает живая копия
     *         (она покажет окно по нашей просьбе)
     * @throws Stuck работает зависшая копия, и закрыть её не получилось
     */
    static SingleInstance acquire(Path home, Consumer<String> say) throws Stuck {
        var mine = tryLock(home);

        if (mine != null) {
            return mine;
        }

        // Файл с портом пишется сразу после замка — если его ещё нет, подождём чуть-чуть
        var holder = read(home.resolve(INFO));

        for (var i = 0; i < 6 && holder == null; i++) {
            sleep(500);
            holder = read(home.resolve(INFO));
        }

        if (holder != null && ask(holder.port(), 15_000)) {
            return null;
        }

        // Замок держит процесс, который не отвечает: зависший V.I.R.U.S. — закрываем его
        var pid = holder == null ? -1 : holder.pid();
        say.accept("Прошлая копия V.I.R.U.S." + (pid > 0 ? " (процесс " + pid + ")" : "") + " не отвечает — закрываю её.");

        if (pid > 0 && pid != ProcessHandle.current().pid()) {
            kill(pid);
        }

        // Ждём, пока Windows отпустит замок
        for (var i = 0; i < 40; i++) {
            mine = tryLock(home);

            if (mine != null) {
                return mine;
            }

            sleep(250);
        }

        throw new Stuck(pid, "V.I.R.U.S. уже запущен" + (pid > 0 ? " (процесс " + pid + ")" : "")
                + ", но не отвечает, и закрыть его не получилось. Закрой javaw.exe в Диспетчере задач и запусти снова.");
    }

    record Holder(long pid, int port) {
    }

    static Holder read(Path file) {
        try {
            var parts = Files.readString(file, StandardCharsets.UTF_8).strip().split("\\s+");
            return new Holder(Long.parseLong(parts[0]), Integer.parseInt(parts[1]));
        } catch (Exception e) {
            return null;
        }
    }

    /** Попросить копию на порту показать окно; true — она ответила, что жива. */
    static boolean ask(int port, int timeoutMs) {
        try (var client = new Socket()) {
            client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 2000);
            client.setSoTimeout(timeoutMs);
            client.getOutputStream().write((SHOW + "\n").getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
            var reply = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8)).readLine();
            return OK.equals(reply == null ? null : reply.strip());
        } catch (IOException e) {
            return false;
        }
    }

    private static SingleInstance tryLock(Path home) {
        FileChannel channel = null;

        try {
            Files.createDirectories(home);
            channel = FileChannel.open(home.resolve(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var lock = channel.tryLock();

            if (lock == null) {
                channel.close();
                return null;
            }

            // Порт — любой свободный: фиксированный могла занять чужая программа или резерв портов Windows
            var socket = new ServerSocket();
            socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            var info = home.resolve(INFO);
            Files.writeString(info, ProcessHandle.current().pid() + " " + socket.getLocalPort() + "\n", StandardCharsets.UTF_8);
            return new SingleInstance(channel, lock, socket, info);
        } catch (java.nio.channels.OverlappingFileLockException e) {
            close(channel);
            return null;
        } catch (IOException e) {
            close(channel);
            // Замок у другого процесса (Windows отвечает ошибкой, а не null) — значит, не наш
            return null;
        }
    }

    private static void close(FileChannel channel) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // всё равно бросаем
            }
        }
    }

    /** Закрыть зависшую копию вместе с её детьми (ботами, помощниками) — новая запустит своих. */
    static void kill(long pid) {
        if (SystemInfo.isWindows()) {
            try {
                var process = new ProcessBuilder("taskkill", "/PID", String.valueOf(pid), "/T", "/F")
                        .redirectErrorStream(true).start();
                process.getOutputStream().close();
                process.getInputStream().readAllBytes();
                process.waitFor(15, TimeUnit.SECONDS);
                return;
            } catch (IOException e) {
                // попробуем средствами Java
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        ProcessHandle.of(pid).ifPresent(handle -> {
            handle.descendants().forEach(ProcessHandle::destroyForcibly);
            handle.destroyForcibly();
        });
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Показать окно по просьбе следующих копий; просьба, пришедшая до окна, выполнится сейчас. */
    void onShow(Runnable action) {
        show = action;

        if (pending) {
            pending = false;
            javax.swing.SwingUtilities.invokeLater(action);
        }
    }

    /**
     * Слушает просьбы следующих копий с самого запуска. «ok» отвечаем, когда
     * поток окна откликнулся (или окна ещё нет — мы только запускаемся):
     * зависший поток окна ответа не даст, и вторая копия поймёт, что мы зависли.
     */
    private void listen() {
        var listener = new Thread(() -> {
            while (!socket.isClosed()) {
                try (var client = socket.accept()) {
                    client.setSoTimeout(2000);
                    var line = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8)).readLine();

                    if (SHOW.equals(line == null ? null : line.strip())) {
                        var action = show;

                        if (action == null) {
                            pending = true;
                        } else {
                            var done = new FutureTask<Void>(action, null);
                            javax.swing.SwingUtilities.invokeLater(done);
                            done.get(10, TimeUnit.SECONDS);
                        }

                        client.getOutputStream().write((OK + "\n").getBytes(StandardCharsets.UTF_8));
                        client.getOutputStream().flush();
                    }
                } catch (Exception e) {
                    // соединение оборвалось или окно не ответило — ждём следующего
                }
            }
        }, "virus-single-instance");
        listener.setDaemon(true);
        listener.start();
    }

    void release() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // и так закрываемся
        }

        try {
            Files.deleteIfExists(info);
        } catch (IOException ignored) {
            // не страшно: без замка файл ничего не значит
        }

        try {
            lock.release();
        } catch (IOException ignored) {
            // снимется с закрытием
        }

        close(channel);
    }
}
