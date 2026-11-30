package ru.virus.manager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SingleInstanceTest {

    @Test
    void secondCopyAsksTheFirstToShowAndLeaves(@TempDir Path home) throws Exception {
        var said = new ArrayList<String>();
        var first = SingleInstance.acquire(home, said::add);
        assertNotNull(first, "первая копия берёт замок");

        try {
            var holder = SingleInstance.read(home.resolve(SingleInstance.INFO));
            assertEquals(ProcessHandle.current().pid(), holder.pid());

            // Окна ещё нет — просьбу запоминаем и отвечаем «живы»
            assertTrue(SingleInstance.ask(holder.port(), 3000));
            var shown = new AtomicInteger();
            first.onShow(shown::incrementAndGet);
            javax.swing.SwingUtilities.invokeAndWait(() -> { });
            assertEquals(1, shown.get(), "просьба, пришедшая до окна, выполнилась");

            assertTrue(SingleInstance.ask(holder.port(), 3000));
            javax.swing.SwingUtilities.invokeAndWait(() -> { });
            assertEquals(2, shown.get());
        } finally {
            first.release();
        }

        assertFalse(Files.exists(home.resolve(SingleInstance.INFO)), "файл с портом убран");
        var again = SingleInstance.acquire(home, said::add);
        assertNotNull(again, "после выхода замок свободен");
        again.release();
    }

    @Test
    void silentHolderIsNotTakenForALiveCopy() throws Exception {
        // Порт, который принимает соединения, но молчит, — как зависший V.I.R.U.S.
        try (var mute = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            assertFalse(SingleInstance.ask(mute.getLocalPort(), 500));
        }

        assertFalse(SingleInstance.ask(1, 300), "никого нет — не живая копия");
    }

    @Test
    void orphanServerCopyIsFoundByItsRealJar() {
        // Сервер запускается через {jar}: копия без V.I.R.U.S. видна по настоящему имени jar
        var copies = Duplicates.pick(java.util.Map.of(
                        4242L, "\"C:\\Java\\bin\\java.exe\" -Xms1G -Xmx4G -jar paper-1.21.11.jar nogui",
                        7L, "\"C:\\Java\\bin\\java.exe\" -jar paper-1.21.11.jar nogui"),
                java.util.Set.of("paper-1.21.11.jar"), java.util.Set.of(7L));
        assertEquals(1, copies.size());
        assertEquals(4242L, copies.getFirst().pid(), "наш процесс не трогаем");

        var doctor = new Doctor();
        doctor.feed("java.io.IOException: Процесс не может получить доступ к файлу, так как часть этого файла заблокирована "
                + "другим процессом", 1000);
        assertTrue(doctor.active(1000).stream().anyMatch(issue -> issue.id().equals("world-lock")));
    }

    @Test
    void guardListsChildrenWithStartTimeAndScriptKillsOnlyThem() {
        var me = ProcessHandle.current().pid();
        var text = ChildGuard.lines(java.util.List.of(me, 999_999_999L));
        assertTrue(text.startsWith(me + " "), text);
        assertEquals(1, text.lines().count(), "несуществующий процесс не пишем");
        var script = ChildGuard.script(42, Path.of("C:\\V.I.R.U.S\\logs\\children-42.txt"));
        assertTrue(script.contains("Wait-Process -Id $parent") && script.contains("$parent = 42"));
        assertTrue(script.contains("taskkill /PID $p[0] /T /F"));
        assertTrue(script.contains("StartTime"), "чужой процесс с тем же номером не трогаем");
    }

    @Test
    void autostartAnswerIsCachedForTheWindow(@TempDir Path startup) throws Exception {
        var autostart = new Autostart(startup, "javaw", startup.resolve("virus.jar"));
        assertFalse(autostart.enabledCached());
        autostart.enable();
        assertTrue(autostart.enabledCached(), "включили — окно видит сразу, без schtasks");
        autostart.disable();
        assertFalse(autostart.enabledCached());
        assertFalse(autostart.refreshCached());
    }

    @Test
    void jobKillsManagedProcessesWhenVirusDies() {
        var script = ProcessJob.script();
        assertTrue(script.contains("0x2000"), "KILL_ON_JOB_CLOSE — закрыть всех вместе с V.I.R.U.S.");
        assertTrue(script.contains("DuplicateHandle") && script.contains("CloseHandle(job)"),
                "ручку держит только V.I.R.U.S., помощник свою закрывает");
        assertTrue(script.contains("OpenProcess(0x0100 | 0x0001"), "для задания нужны SET_QUOTA и TERMINATE");
        assertTrue(script.lines().anyMatch(line -> line.equals("'@")), "конец C#-вставки — с начала строки");
        // Вне Windows ничего не делает и не ждёт
        ProcessJob.startInBackground();
        ProcessJob.add(ProcessHandle.current().pid());
        assertFalse(ProcessJob.ready());
    }

    @Test
    void brokenInfoFileReadsAsNobody(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve(SingleInstance.INFO), "мусор", StandardCharsets.UTF_8);
        assertEquals(null, SingleInstance.read(home.resolve(SingleInstance.INFO)));
    }
}
