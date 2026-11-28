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
    void brokenInfoFileReadsAsNobody(@TempDir Path home) throws Exception {
        Files.writeString(home.resolve(SingleInstance.INFO), "мусор", StandardCharsets.UTF_8);
        assertEquals(null, SingleInstance.read(home.resolve(SingleInstance.INFO)));
    }
}
