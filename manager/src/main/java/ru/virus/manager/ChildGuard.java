package ru.virus.manager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Сторож детей. Если V.I.R.U.S. исчез не штатно (упал в драйвере, его
 * закрыли из Диспетчера задач), его боты, сервер и прокси оставались
 * работать сами по себе — а следующий запуск поднимал вторые копии.
 *
 * <p>Сторож — маленький процесс PowerShell: ждёт, пока V.I.R.U.S. завершится,
 * и закрывает тех, кто записан в logs/children-&lt;pid&gt;.txt (номер процесса и
 * время его запуска — чтобы не тронуть чужой процесс с тем же номером). При
 * обычном выходе V.I.R.U.S. останавливает всех сам, и сторожу делать нечего.
 */
final class ChildGuard {

    private static Path file;
    private static String written = "";

    private ChildGuard() {
    }

    static Path fileFor(Path home, long pid) {
        return home.resolve("logs").resolve("children-" + pid + ".txt");
    }

    static void start(Path home) {
        if (!SystemInfo.isWindows()) {
            return;
        }

        var pid = ProcessHandle.current().pid();
        file = fileFor(home, pid);

        try {
            Files.createDirectories(file.getParent());
            var encoded = java.util.Base64.getEncoder().encodeToString(script(pid, file).getBytes(StandardCharsets.UTF_16LE));
            var process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                    "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process.getOutputStream().close();
        } catch (IOException e) {
            Virus.say("Сторож процессов не запустился: " + e.getMessage());
        }
    }

    /** Кого закрыть, если V.I.R.U.S. исчезнет: строки «pid время-запуска». Пишем, только когда список поменялся. */
    static synchronized void update(List<Long> pids) {
        if (file == null) {
            return;
        }

        var text = lines(pids);

        if (text.equals(written)) {
            return;
        }

        try {
            var temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, text, StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            written = text;
        } catch (IOException e) {
            // в следующую секунду попробуем снова
        }
    }

    static String lines(List<Long> pids) {
        var lines = new ArrayList<String>();

        for (var pid : pids) {
            ProcessHandle.of(pid).flatMap(handle -> handle.info().startInstant())
                    .ifPresent(started -> lines.add(pid + " " + started.truncatedTo(java.time.temporal.ChronoUnit.MILLIS)));
        }

        return String.join("\n", lines) + (lines.isEmpty() ? "" : "\n");
    }

    static String script(long parent, Path file) {
        var path = file.toString().replace("'", "''");
        return """
                $ErrorActionPreference = 'SilentlyContinue'
                $parent = %PARENT%
                $file = '%FILE%'
                Wait-Process -Id $parent
                Start-Sleep -Seconds 2
                if (Test-Path -LiteralPath $file) {
                  foreach ($line in Get-Content -LiteralPath $file) {
                    $p = $line.Split(' ')
                    if ($p.Count -lt 2) { continue }
                    $proc = Get-Process -Id ([int]$p[0])
                    if ($proc -eq $null) { continue }
                    $want = [DateTime]::Parse($p[1]).ToUniversalTime()
                    # Тот же процесс, а не чужой с тем же номером: время запуска совпадает
                    if ([Math]::Abs(($proc.StartTime.ToUniversalTime() - $want).TotalSeconds) -lt 5) {
                      taskkill /PID $p[0] /T /F | Out-Null
                    }
                  }
                  Remove-Item -LiteralPath $file
                }
                """.replace("%PARENT%", String.valueOf(parent)).replace("%FILE%", path);
    }
}
