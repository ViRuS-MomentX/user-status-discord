package ru.virus.manager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Боты, сервер и прокси живут ровно столько, сколько V.I.R.U.S. — это
 * обеспечивает сама Windows. Их процессы складываются в «задание» (Job
 * Object) с правилом «закрыть всех, когда закрылся последний держатель».
 * Держатель один — сам V.I.R.U.S.: упал он, сняли его в Диспетчере задач,
 * погасили компьютер — Windows тут же закрывает всех его подопечных, и
 * никакие копии не остаются работать без присмотра.
 *
 * <p>Java сама так не умеет, поэтому задание заводит помощник PowerShell:
 * создаёт его с именем, отдаёт ручку V.I.R.U.S. и свою закрывает; потом по
 * строке «add pid» кладёт туда новый процесс. Своей ручки между делами
 * помощник не держит, иначе задание пережило бы V.I.R.U.S. В задание идут
 * только процессы из списка V.I.R.U.S. — обновлятор, OpenRGB и прочие
 * программы живут сами по себе.
 */
final class ProcessJob {

    private static Process helper;
    private static OutputStreamWriter input;
    private static BufferedReader output;
    private static volatile boolean ready;
    /** Задание заводится в фоне с самого запуска; процессы, запущенные раньше, подождут его. */
    private static final java.util.concurrent.CountDownLatch STARTED = new java.util.concurrent.CountDownLatch(1);
    private static volatile boolean starting;

    private ProcessJob() {
    }

    static boolean ready() {
        return ready;
    }

    /** Завести задание. Не на потоке окна: помощник собирается секунду-две. */
    /** Завести задание в фоне — сразу после запуска V.I.R.U.S. */
    static void startInBackground() {
        if (!SystemInfo.isWindows()) {
            STARTED.countDown();
            return;
        }

        starting = true;
        var thread = new Thread(ProcessJob::start, "virus-job-start");
        thread.setDaemon(true);
        thread.start();
    }

    static synchronized void start() {
        if (!SystemInfo.isWindows() || helper != null) {
            STARTED.countDown();
            return;
        }

        try {
            var name = "Local\\VIRUS-" + ProcessHandle.current().pid();
            var encoded = java.util.Base64.getEncoder().encodeToString(script().getBytes(StandardCharsets.UTF_16LE));
            helper = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                    "-ExecutionPolicy", "Bypass", "-EncodedCommand", encoded).redirectErrorStream(true).start();
            input = new OutputStreamWriter(helper.getOutputStream(), StandardCharsets.US_ASCII);
            output = new BufferedReader(new InputStreamReader(helper.getInputStream(), StandardCharsets.UTF_8));
            var answer = ask("create " + ProcessHandle.current().pid() + " " + name);
            ready = "ok".equals(answer);
            Virus.say(ready ? "Боты и сервер закроются вместе с V.I.R.U.S., как бы он ни завершился."
                    : "Задание Windows для процессов не завелось: " + answer);
        } catch (Exception e) {
            Virus.say("Задание Windows для процессов не завелось: " + e.getMessage());
        } finally {
            STARTED.countDown();
        }
    }

    /** Положить процесс в задание: он закроется вместе с V.I.R.U.S. */
    static void add(long pid) {
        if (!starting) {
            return;
        }

        try {
            STARTED.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }

        addNow(pid);
    }

    private static synchronized void addNow(long pid) {
        if (!ready) {
            return;
        }

        var answer = ask("add " + pid);

        if (!"ok".equals(answer)) {
            Virus.say("Процесс " + pid + " не попал в задание Windows: " + answer);
        }
    }

    private static String ask(String line) {
        try {
            input.write(line + "\n");
            input.flush();
            // Ответ — одна строка; помощник не ответил за 20 с — считаем, что не вышло
            var reader = output;
            var result = new java.util.concurrent.CompletableFuture<String>();
            var thread = new Thread(() -> {
                try {
                    result.complete(reader.readLine());
                } catch (Exception e) {
                    result.complete(null);
                }
            }, "virus-job-answer");
            thread.setDaemon(true);
            thread.start();
            var answer = result.get(20, TimeUnit.SECONDS);
            return answer == null ? "помощник закрылся" : answer.strip();
        } catch (Exception e) {
            ready = false;
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    /**
     * Помощник: «create pid name» — задание с «закрыть всех при закрытии»,
     * ручка передаётся V.I.R.U.S.; «add pid» — открыть задание по имени и
     * положить туда процесс. Отвечает «ok» или текстом ошибки.
     */
    static String script() {
        return """
                $ErrorActionPreference = 'Stop'
                [Console]::OutputEncoding = [Text.Encoding]::UTF8
                Add-Type -TypeDefinition @'
                using System;
                using System.Runtime.InteropServices;
                public static class VirusJob {
                  [StructLayout(LayoutKind.Sequential)] struct Basic {
                    public long PerProcessUserTimeLimit; public long PerJobUserTimeLimit; public uint LimitFlags;
                    public UIntPtr MinimumWorkingSetSize; public UIntPtr MaximumWorkingSetSize; public uint ActiveProcessLimit;
                    public UIntPtr Affinity; public uint PriorityClass; public uint SchedulingClass; }
                  [StructLayout(LayoutKind.Sequential)] struct Io {
                    public ulong a; public ulong b; public ulong c; public ulong d; public ulong e; public ulong f; }
                  [StructLayout(LayoutKind.Sequential)] struct Extended {
                    public Basic BasicLimit; public Io IoInfo; public UIntPtr ProcessMemoryLimit; public UIntPtr JobMemoryLimit;
                    public UIntPtr PeakProcessMemoryUsed; public UIntPtr PeakJobMemoryUsed; }
                  [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
                  static extern IntPtr CreateJobObject(IntPtr attributes, string name);
                  [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
                  static extern IntPtr OpenJobObject(uint access, bool inherit, string name);
                  [DllImport("kernel32.dll", SetLastError = true)]
                  static extern bool SetInformationJobObject(IntPtr job, int cls, ref Extended info, uint length);
                  [DllImport("kernel32.dll", SetLastError = true)]
                  static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
                  [DllImport("kernel32.dll", SetLastError = true)]
                  static extern IntPtr OpenProcess(uint access, bool inherit, int pid);
                  [DllImport("kernel32.dll")]
                  static extern IntPtr GetCurrentProcess();
                  [DllImport("kernel32.dll", SetLastError = true)]
                  static extern bool DuplicateHandle(IntPtr sourceProcess, IntPtr source, IntPtr targetProcess,
                    out IntPtr target, uint access, bool inherit, uint options);
                  [DllImport("kernel32.dll")]
                  static extern bool CloseHandle(IntPtr handle);

                  static string Error(string what) { return what + ": ошибка Windows " + Marshal.GetLastWin32Error(); }

                  public static string Create(int owner, string name) {
                    IntPtr job = CreateJobObject(IntPtr.Zero, name);
                    if (job == IntPtr.Zero) return Error("задание не создалось");
                    var info = new Extended();
                    // KILL_ON_JOB_CLOSE: закрылась последняя ручка — закрыть всех; BREAKAWAY_OK — дети могут выйти сами
                    info.BasicLimit.LimitFlags = 0x2000 | 0x800;
                    if (!SetInformationJobObject(job, 9, ref info, (uint) Marshal.SizeOf(typeof(Extended)))) {
                      CloseHandle(job); return Error("правило задания не встало"); }
                    IntPtr virus = OpenProcess(0x0040, false, owner);
                    if (virus == IntPtr.Zero) { CloseHandle(job); return Error("V.I.R.U.S. не открылся"); }
                    IntPtr copy;
                    bool given = DuplicateHandle(GetCurrentProcess(), job, virus, out copy, 0, false, 2);
                    CloseHandle(virus);
                    CloseHandle(job);
                    return given ? "ok" : Error("ручка не передалась");
                  }

                  public static string Add(string name, int pid) {
                    IntPtr job = OpenJobObject(0x0001 | 0x0010, false, name);
                    if (job == IntPtr.Zero) return Error("задание не открылось");
                    IntPtr process = OpenProcess(0x0100 | 0x0001, false, pid);
                    if (process == IntPtr.Zero) { CloseHandle(job); return Error("процесс не открылся"); }
                    bool ok = AssignProcessToJobObject(job, process);
                    string result = ok ? "ok" : Error("процесс не лёг в задание");
                    CloseHandle(process);
                    CloseHandle(job);
                    return result;
                  }
                }
                '@
                $reader = New-Object System.IO.StreamReader([Console]::OpenStandardInput())
                $name = ''
                while ($true) {
                  $line = $reader.ReadLine()
                  if ($line -eq $null) { break }
                  $p = $line.Split(' ')
                  try {
                    if ($p[0] -eq 'create') { $name = $p[2]; [Console]::WriteLine([VirusJob]::Create([int]$p[1], $name)) }
                    elseif ($p[0] -eq 'add') { [Console]::WriteLine([VirusJob]::Add($name, [int]$p[1])) }
                    else { [Console]::WriteLine('непонятная команда') }
                  } catch { [Console]::WriteLine('ошибка: ' + $_.Exception.Message) }
                }
                """;
    }
}
