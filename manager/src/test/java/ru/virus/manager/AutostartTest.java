package ru.virus.manager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutostartTest {

    @Test
    void scriptRunsHiddenInBackground(@TempDir Path startup) throws Exception {
        var jar = Path.of("C:\\My bots\\virus.jar");
        var autostart = new Autostart(startup, "C:\\Program Files\\Java\\bin\\javaw.exe", jar);

        assertFalse(autostart.isEnabled());
        autostart.enable();
        assertTrue(autostart.isEnabled());

        var bytes = Files.readAllBytes(startup.resolve("V.I.R.U.S.vbs"));
        assertTrue(bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE, "нужна метка UTF-16LE, иначе русский путь сломается");

        var script = new String(bytes, StandardCharsets.UTF_16LE);
        assertTrue(script.contains("java = \"C:\\Program Files\\Java\\bin\\javaw.exe\""), script);
        assertTrue(script.contains("If Not fso.FileExists(java) Then java = \"javaw.exe\""), "Java переехала — берём из PATH");
        assertTrue(script.contains("-jar \"\"C:\\My bots\\virus.jar\"\""), script);
        assertTrue(script.contains("--background"), script);
        assertTrue(script.contains(", 0, False"), "без окна и без ожидания");

        autostart.disable();
        assertFalse(autostart.isEnabled());
    }

    @Test
    void repairRewritesScriptWhenJavaMoved(@TempDir Path startup) throws Exception {
        var jar = Path.of("C:\\My bots\\virus.jar");
        new Autostart(startup, "C:\\Java\\jdk-25.0.1\\bin\\javaw.exe", jar).enable();
        var updated = new Autostart(startup, "C:\\Java\\jdk-25.0.2\\bin\\javaw.exe", jar);
        updated.repair();
        var script = Files.readString(startup.resolve("V.I.R.U.S.vbs"), StandardCharsets.UTF_16LE);
        assertTrue(script.contains("jdk-25.0.2") && !script.contains("jdk-25.0.1"), script);
        assertTrue(updated.isEnabled());
    }

    @Test
    void notWindowsMeansNotSupported() {
        assertFalse(new Autostart(null, "javaw", Path.of("virus.jar")).isSupported());
        assertFalse(new Autostart(Path.of("."), "javaw", null).isSupported());
    }
}
