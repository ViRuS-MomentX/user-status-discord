package ru.virus.manager;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeviceTest {

    HttpServer http;
    ServerSocket rgbServer;

    @AfterEach
    void down() throws IOException {
        if (http != null) {
            http.stop(0);
        }
        if (rgbServer != null) {
            rgbServer.close();
        }
    }

    // ----------------------------------------------------------------- OpenRGB

    /** Описание устройства в протоколе 0 — так, как его шлёт OpenRGB. */
    static byte[] controller(String name, int type, int leds) {
        return controller(name, type, leds, 0);
    }

    /** Описание устройства в формате нужной версии протокола: с 1-й — производитель, с 3-й — яркость режимов. */
    static byte[] controller(String name, int type, int leds, int protocol) {
        var out = new Out();
        out.i32(type);
        out.str(name);
        if (protocol >= 1) {
            out.str("Vendor");
        }
        out.str("описание").str("1.0").str("SN").str("USB");
        out.u16(2).i32(0);                              // два режима, активный 0
        out.str("Direct");
        for (var i = 0; i < (protocol >= 3 ? 12 : 9); i++) {
            out.i32(i);
        }
        out.u16(2).i32(0xFF).i32(0xFF00);               // у режима два цвета
        out.str("Static");
        // значение 7, флаги: ручное сохранение; скорость мин/макс; [яркость мин/макс]; цветов 1/1; скорость;
        // [яркость]; направление; цвет режима
        out.i32(7).i32(OpenRgb.FLAG_MANUAL_SAVE).i32(0).i32(0);
        if (protocol >= 3) {
            out.i32(0).i32(100);
        }
        out.i32(1).i32(1).i32(0);
        if (protocol >= 3) {
            out.i32(100);
        }
        out.i32(0).i32(OpenRgb.COLORS_MODE_SPECIFIC);
        out.u16(1).i32(0);
        out.u16(1);                                     // одна зона
        out.str("Keys").i32(1).i32(leds).i32(leds).i32(leds);
        out.u16(8).i32(1).i32(1);                       // матрица 1×1 без ячеек — 8 байт
        out.u16(leds);
        for (var i = 0; i < leds; i++) {
            out.str("Key " + i).i32(i);
        }
        out.u16(leds);
        for (var i = 0; i < leds; i++) {
            out.i32(0);
        }
        var body = out.bytes();
        var full = ByteBuffer.allocate(4 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        full.putInt(4 + body.length).put(body);
        return full.array();
    }

    static final class Out {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        Out i32(int value) {
            var b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
            bytes.writeBytes(b);
            return this;
        }

        Out u16(int value) {
            bytes.writeBytes(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) value).array());
            return this;
        }

        Out str(String text) {
            var raw = (text + "\0").getBytes(StandardCharsets.UTF_8);
            u16(raw.length);
            bytes.writeBytes(raw);
            return this;
        }

        byte[] bytes() {
            return bytes.toByteArray();
        }
    }

    record Packet(int device, int id, byte[] body) {
    }

    /** Поддельный OpenRGB: два устройства, запоминает, что ему прислали. */
    /** Сколько устройств «видит» поддельный OpenRGB — в проверке растёт, как при поиске устройств. */
    final java.util.concurrent.atomic.AtomicInteger fakeCount = new java.util.concurrent.atomic.AtomicInteger(3);
    /** Сколько раз к нему подключались. */
    final java.util.concurrent.atomic.AtomicInteger connections = new java.util.concurrent.atomic.AtomicInteger();
    /** Версия протокола поддельного OpenRGB; 0 — старый, на вопрос о версии молчит. */
    volatile int fakeProtocol = 3;

    List<Packet> fakeOpenRgb() throws IOException {
        var got = new CopyOnWriteArrayList<Packet>();
        rgbServer = new ServerSocket(0);
        var acceptor = new Thread(() -> {
            while (!rgbServer.isClosed()) {
                try {
                    var client = rgbServer.accept();
                    connections.incrementAndGet();
                    var serve = new Thread(() -> serve(client, got));
                    serve.setDaemon(true);
                    serve.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        return got;
    }

    private void serve(java.net.Socket client, List<Packet> got) {
        {
            try (var socket = client) {
                var in = new DataInputStream(socket.getInputStream());
                var out = socket.getOutputStream();

                while (true) {
                    var header = new byte[16];
                    in.readFully(header);
                    var h = ByteBuffer.wrap(header, 4, 12).order(ByteOrder.LITTLE_ENDIAN);
                    var device = h.getInt();
                    var id = h.getInt();
                    var body = new byte[h.getInt()];
                    in.readFully(body);
                    got.add(new Packet(device, id, body));

                    byte[] reply = switch (id) {
                        case OpenRgb.CONTROLLER_COUNT -> ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                                .putInt(fakeCount.get()).array();
                        case OpenRgb.PROTOCOL_VERSION -> fakeProtocol == 0 ? null
                                : ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(fakeProtocol).array();
                        case OpenRgb.CONTROLLER_DATA -> device == 0 ? controller("JONSBO CR-1000", 3, 12, protocolOf(body))
                                : device == 1 ? controller("Attack Shark X98", 5, 98, protocolOf(body))
                                : controller("MSI MYSTIC LIGHT", 0, 0, protocolOf(body));
                        default -> null;
                    };

                    if (reply != null) {
                        // Сперва непрошеное «список изменился» — клиент должен его пропустить
                        if (id == OpenRgb.CONTROLLER_COUNT) {
                            out.write(header(0, 100, 0));
                        }
                        out.write(header(device, id, reply.length));
                        out.write(reply);
                        out.flush();
                    }
                }
            } catch (IOException ignored) {
                // клиент ушёл
            }
        }
    }

    /** Клиент просит описание в той версии, о которой договорились: 4 байта с номером, пусто — версия 0. */
    static int protocolOf(byte[] body) {
        return body.length >= 4 ? ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt() : 0;
    }

    static byte[] header(int device, int id, int size) {
        var b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        b.put("ORGB".getBytes(StandardCharsets.US_ASCII)).putInt(device).putInt(id).putInt(size);
        return b.array();
    }

    @Test
    void openRgbListsDevicesAndPaints() throws Exception {
        var got = fakeOpenRgb();

        try (var rgb = new OpenRgb("127.0.0.1", rgbServer.getLocalPort())) {
            var devices = rgb.devices();
            assertEquals(3, devices.size());
            assertEquals("JONSBO CR-1000", devices.get(0).name());
            assertEquals("охлаждение", devices.get(0).kind());
            assertEquals(98, devices.get(1).leds());
            assertEquals("клавиатура", devices.get(1).kind());

            rgb.paint(devices.get(1), new Color(10, 20, 30));

            // Светодиодов нет — красится режимом «Static»
            var board = devices.get(2);
            assertEquals(0, board.leds());
            assertEquals("Static", board.solid().name());
            rgb.paint(board, new Color(200, 0, 100));
        }

        var deadline = System.currentTimeMillis() + 3000;
        while (got.stream().noneMatch(p -> p.id() == OpenRgb.UPDATE_LEDS) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }

        assertEquals(OpenRgb.SET_CLIENT_NAME, got.getFirst().id());
        var custom = got.stream().filter(p -> p.id() == OpenRgb.SET_CUSTOM_MODE).findFirst().orElseThrow();
        assertEquals(1, custom.device());

        var leds = got.stream().filter(p -> p.id() == OpenRgb.UPDATE_LEDS).findFirst().orElseThrow();
        var body = ByteBuffer.wrap(leds.body()).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(leds.body().length, body.getInt());
        assertEquals(98, body.getShort());
        // На светодиод уходит цвет с гамма-коррекцией: экранные 10/20/30 — это почти темнота
        var led = LedColor.correct(new Color(10, 20, 30));
        assertEquals(led.getRed(), body.get());
        assertEquals(led.getGreen(), body.get());
        assertEquals(led.getBlue(), body.get());

        deadline = System.currentTimeMillis() + 3000;
        while (got.stream().noneMatch(p -> p.id() == OpenRgb.UPDATE_MODE) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }

        var mode = got.stream().filter(p -> p.id() == OpenRgb.UPDATE_MODE).findFirst().orElseThrow();
        assertEquals(2, mode.device());
        var m = ByteBuffer.wrap(mode.body()).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(mode.body().length, m.getInt());
        assertEquals(1, m.getInt(), "номер режима Static");
        var nameLength = m.getShort();
        m.position(m.position() + nameLength);
        assertEquals(7, m.getInt(), "значение режима — как прислал OpenRGB");
        m.position(m.position() + 11 * 4);           // флаги … цвет режима — 11 полей в версии 3
        assertEquals(1, m.getShort());
        assertEquals((byte) LedColor.correct(new Color(200, 0, 100)).getRed(), m.get());
    }

    @Test
    void openRgbNotRunningIsExplained() throws Exception {
        var free = new ServerSocket(0);
        var port = free.getLocalPort();
        free.close();

        var error = org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> new OpenRgb("127.0.0.1", port));
        assertTrue(error.getMessage().contains("SDK Server"), error.getMessage());
    }

    // ----------------------------------------------------------------- сеть

    String serveSpeed() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/__down", exchange -> {
            var query = exchange.getRequestURI().getQuery();
            var bytes = Long.parseLong(query.substring(query.indexOf('=') + 1));
            bytes = Math.min(bytes, 3_000_000);
            exchange.sendResponseHeaders(200, bytes == 0 ? -1 : bytes);
            var chunk = new byte[64 * 1024];
            for (long left = bytes; left > 0; left -= chunk.length) {
                exchange.getResponseBody().write(chunk, 0, (int) Math.min(chunk.length, left));
            }
            exchange.close();
        });
        http.createContext("/__up", exchange -> {
            exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        http.createContext("/", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        http.start();
        return "http://127.0.0.1:" + http.getAddress().getPort();
    }

    @Test
    void speedTestMeasuresBothWays() throws Exception {
        var probe = new NetProbe(serveSpeed());
        var reports = new CopyOnWriteArrayList<Double>();

        assertTrue(probe.ping() >= 0);
        var down = probe.download(reports::add);
        var up = probe.upload(reports::add);

        assertTrue(down > 0, "загрузка: " + down);
        assertTrue(up > 0, "отдача: " + up);
        assertFalse(reports.isEmpty());
    }

    @Test
    void anyAnswerMeansReachable() throws Exception {
        var base = serveSpeed();
        var result = new NetProbe(base).check(base + "/api");
        assertTrue(result.ok(), "401 — сервер ответил, значит связь есть");

        http.stop(0);
        http = null;
        var dead = new NetProbe(base).check(base + "/api");
        assertFalse(dead.ok());
        assertEquals("соединение не установилось", dead.note());
    }

    @Test
    void blockingIsExplained() {
        assertTrue(NetProbe.explain(new IOException("Remote host terminated the handshake")).contains("блокировку"));
        assertTrue(NetProbe.explain(new java.net.http.HttpTimeoutException("request timed out")).contains("не отвечает"));
    }

    @Test
    void mathAndLook() {
        assertEquals(8.0, NetProbe.mbps(1_000_000, 1000), 1e-9);
        assertEquals(new Color(50, 0, 128), DevicePage.dim(new Color(100, 0, 255), 50));
        assertEquals("16 ГБ", SystemInfo.size(16L * 1024 * 1024 * 1024));

        var gauge = new Gauge();
        gauge.set(320, "");
        assertEquals(500, gauge.scale());
    }

    @Test
    void loadIsReadable() {
        var load = SystemInfo.load();
        assertTrue(load.memoryTotal() > 0);
    }

    @Test
    void modesPlayFrameByFrameThroughOpenRgb() throws Exception {
        var got = fakeOpenRgb();
        var settings = new SignalRgb.Live(() -> 0.5);
        settings.mode = 3; // радужная волна
        var animator = new RgbAnimator(settings, text -> { });
        animator.port = rgbServer.getLocalPort();
        animator.start("127.0.0.1");

        try {
            var deadline = System.currentTimeMillis() + 5000;

            while (got.stream().filter(p -> p.id() == OpenRgb.UPDATE_LEDS && p.device() == 1).count() < 5
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
        } finally {
            animator.stop();
        }

        var frames = got.stream().filter(p -> p.id() == OpenRgb.UPDATE_LEDS && p.device() == 1).toList();
        assertTrue(frames.size() >= 5, "кадры идут: " + frames.size());
        assertTrue(got.stream().anyMatch(p -> p.id() == OpenRgb.SET_CUSTOM_MODE && p.device() == 1), "свой режим включён");
        // 98 светодиодов клавиатуры, и волна правда двигается: соседние кадры разные
        assertEquals(4 + 2 + 4 * 98, frames.getFirst().body().length);
        assertFalse(java.util.Arrays.equals(frames.getFirst().body(), frames.getLast().body()), "кадры меняются");
    }

    @Test
    void everyModeLights() {
        for (var mode : SignalRgb.MODES) {
            var lit = false;

            for (var t = 0.0; t < 3 && !lit; t += 0.1) {
                for (var color : Glow.frame(mode.id(), t, 30, new Color(0x39FF8A), new Color(0x8A2BE2), 0.3, 100, true, 0)) {
                    lit |= color.getRed() + color.getGreen() + color.getBlue() > 60;
                }
            }

            assertTrue(lit, "режим «" + mode.name() + "» хоть раз светится");
        }

        // Выключено и яркость — работают в любом режиме
        for (var color : Glow.frame(2, 1, 10, Color.RED, Color.BLUE, 0, 100, false, 0)) {
            assertEquals(Color.BLACK, color);
        }

        assertEquals(new Color(128, 0, 0), Glow.frame(0, 0, 1, Color.RED, Color.BLUE, 0, 50, true, 0)[0]);
    }

    @Test
    void redStaysRedOnLeds() {
        LedColor.gamma = 2.2;
        LedColor.red = LedColor.green = LedColor.blue = 1;

        // Красный пресет: без поправки зелёный и синий горели на 1/8 — розовый
        var red = LedColor.correct(new Color(0xFF, 0x20, 0x20));
        assertEquals(255, red.getRed());
        assertTrue(red.getGreen() <= 3 && red.getBlue() <= 3, red.toString());

        // Белый и чёрный не меняются, середина темнеет (так глаз и видит)
        assertEquals(Color.WHITE, LedColor.correct(Color.WHITE));
        assertEquals(Color.BLACK, LedColor.correct(Color.BLACK));
        assertTrue(LedColor.correct(new Color(128, 128, 128)).getRed() < 64);

        // Баланс белого: синий приглушён
        LedColor.blue = 0.8;
        assertEquals(204, LedColor.correct(Color.WHITE).getBlue());
        LedColor.blue = 1;

        LedColor.gamma = 1;
        assertEquals(new Color(0xFF, 0x20, 0x20), LedColor.correct(new Color(0xFF, 0x20, 0x20)), "гамма 1 — как есть");
        LedColor.gamma = 2.2;
    }

    @Test
    void argbHeaderZonesAreResizable() throws Exception {
        var got = fakeOpenRgb();

        try (var rgb = new OpenRgb("127.0.0.1", rgbServer.getLocalPort())) {
            var devices = rgb.devices();
            var board = devices.get(2);
            assertEquals(1, board.zones().size());
            var zone = board.zones().getFirst();
            assertEquals("Keys", zone.name());
            assertTrue(devices.get(1).resizable().isEmpty(), "у клавиатуры зону не растянуть");

            // Разъём с 0 светодиодов, можно до 120
            var header = new OpenRgb.Zone(0, "JRAINBOW1", 1, 0, 120, 0);
            var argb = new OpenRgb.Device(2, "MSI MYSTIC LIGHT", "материнская плата", 0, List.of(), List.of(header));
            assertEquals(List.of(header), argb.resizable());
            assertTrue(OpenRgb.applySizes(rgb, List.of(argb), java.util.Map.of("MSI MYSTIC LIGHT|JRAINBOW1", 500)));
            assertFalse(OpenRgb.applySizes(rgb, List.of(argb), java.util.Map.of()), "размер не задан — не трогаем");
        }

        var deadline = System.currentTimeMillis() + 3000;
        while (got.stream().noneMatch(p -> p.id() == OpenRgb.RESIZE_ZONE) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }

        var resize = got.stream().filter(p -> p.id() == OpenRgb.RESIZE_ZONE).findFirst().orElseThrow();
        assertEquals(2, resize.device());
        var body = ByteBuffer.wrap(resize.body()).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0, body.getInt(), "номер зоны");
        assertEquals(120, body.getInt(), "больше, чем умеет разъём, не задаём");
    }

    @Test
    void framesAreSentOnlyWhenNeeded() {
        var red = new Color[] {Color.RED, Color.RED};
        var same = new Color[] {Color.RED, Color.RED};
        var blue = new Color[] {Color.BLUE, Color.RED};

        assertTrue(RgbAnimator.due(red, null, 0, false), "первый кадр — всегда");
        assertFalse(RgbAnimator.due(same, red, 33, false), "статичный режим не шлёт одно и то же 30 раз в секунду");
        assertTrue(RgbAnimator.due(blue, red, 33, false));
        assertFalse(RgbAnimator.due(blue, red, 33, true), "память — не чаще 10 раз в секунду");
        assertTrue(RgbAnimator.due(blue, red, RgbAnimator.SLOW_BUS_MS, true));
        assertTrue(RgbAnimator.due(same, red, RgbAnimator.KEEPALIVE_MS, false), "раз в 5 с — для надёжности");
    }

    @Test
    void untouchedDeviceIsLeftToItsOwnApp() throws Exception {
        var got = fakeOpenRgb();
        var settings = new SignalRgb.Live(() -> 0);
        settings.mode = 3;
        var animator = new RgbAnimator(settings, text -> { });
        animator.port = rgbServer.getLocalPort();
        animator.levels = java.util.Map.of("Attack Shark X98", 0, "JONSBO CR-1000", 50);
        animator.start("127.0.0.1");

        try {
            var deadline = System.currentTimeMillis() + 5000;

            while (got.stream().filter(p -> p.id() == OpenRgb.UPDATE_LEDS && p.device() == 0).count() < 5
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
        } finally {
            animator.stop();
        }

        assertTrue(got.stream().anyMatch(p -> p.id() == OpenRgb.UPDATE_LEDS && p.device() == 0), "JONSBO играет");
        assertTrue(got.stream().noneMatch(p -> p.device() == 1
                        && (p.id() == OpenRgb.UPDATE_LEDS || p.id() == OpenRgb.SET_CUSTOM_MODE)),
                "клавиатура с «не трогать» осталась родной программе");
    }

    @Test
    void ledsArePlacedLikeOnACanvas() {
        // Клавиатура 2×3: в ячейках номера клавиш, одна ячейка пустая
        var keys = new OpenRgb.Zone(0, "Keys", 2, 5, 5, 5, 2, 3, new int[] {0, 1, 2, 4, 3, -1});
        var keyboard = new OpenRgb.Device(0, "KB", "клавиатура", 5, List.of(), List.of(keys));
        var places = keyboard.places();
        assertEquals(5, places.size());
        assertTrue(places.get(0).grid());
        assertEquals(0.5 / 3, places.get(0).x(), 1e-9, "клавиша 0 — слева сверху");
        assertEquals(0.25, places.get(0).y(), 1e-9);
        assertEquals(2.5 / 3, places.get(2).x(), 1e-9, "клавиша 2 — справа сверху");
        assertEquals(1.5 / 3, places.get(3).x(), 1e-9, "клавиша 3 — во втором ряду посередине");
        assertEquals(0.75, places.get(3).y(), 1e-9);

        // Плата с двумя разъёмами: каждый вентилятор получает эффект целиком
        var fans = new OpenRgb.Device(1, "MB", "материнская плата", 6, List.of(), List.of(
                new OpenRgb.Zone(0, "JRAINBOW1", 1, 0, 120, 3), new OpenRgb.Zone(1, "JRAINBOW2", 1, 0, 120, 3)));
        var line = fans.places();
        assertEquals(0.0, line.get(0).x(), 1e-9);
        assertEquals(0.0, line.get(3).x(), 1e-9, "второй разъём начинается заново");
        assertFalse(line.get(0).grid());

        // На клавиатуре «матрица» падает по столбцам — кадр не пустой и разный во времени
        var a = Glow.frame(5, 1.0, places, new Color(0x39FF8A), Color.BLUE, 0, 100, true, 0);
        var b = Glow.frame(5, 1.7, places, new Color(0x39FF8A), Color.BLUE, 0, 100, true, 0);
        assertFalse(java.util.Arrays.equals(a, b));
    }

    @Test
    void lateDevicesArePicked() throws Exception {
        fakeCount.set(2);
        fakeOpenRgb();
        var settings = new SignalRgb.Live(() -> 0);
        var animator = new RgbAnimator(settings, text -> { });
        animator.port = rgbServer.getLocalPort();
        animator.recheckMs = 200;
        animator.start("127.0.0.1");

        try {
            Thread.sleep(600);
            assertEquals(1, connections.get(), "пока устройств столько же — одно подключение");

            // OpenRGB нашёл плату позже остальных
            fakeCount.set(3);
            var deadline = System.currentTimeMillis() + 3000;

            while (connections.get() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }

            assertEquals(2, connections.get(), "режим переподключился и взял новое устройство");
        } finally {
            animator.stop();
        }
    }

    @Test
    void modeChangeFadesInsteadOfJumping() {
        var from = new Color[] {Color.RED};
        var to = new Color[] {Color.BLUE};

        assertEquals(Color.RED, RgbAnimator.blend(from, to, 0)[0]);
        assertEquals(Color.BLUE, RgbAnimator.blend(from, to, 1)[0]);
        var middle = RgbAnimator.blend(from, to, 0.5)[0];
        assertTrue(middle.getRed() > 0 && middle.getBlue() > 0, "посередине — смесь: " + middle);
        assertTrue(middle.getBlue() > middle.getRed(), "переход быстрый в начале — к середине ближе к новому");
        assertEquals(to, RgbAnimator.blend(new Color[2], to, 0.5), "число светодиодов поменялось — сразу новое");
    }

    @Test
    void screenModeFollowsThePicture() {
        // Экран: левая половина красная, правая синяя
        var image = new java.awt.image.BufferedImage(320, 180, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        g.setColor(new Color(200, 40, 40));
        g.fillRect(0, 0, 160, 180);
        g.setColor(new Color(40, 40, 200));
        g.fillRect(160, 0, 160, 180);
        g.dispose();
        // Несколько снимков: прошлый снимок не мешает (сглаживание), полосы устоялись
        for (var i = 0; i < 4; i++) {
            ScreenSampler.take(image);
        }

        var left = ScreenSampler.at(0.1, 0.5, true);
        var right = ScreenSampler.at(0.9, 0.5, false);
        assertTrue(left.getRed() > 150 && left.getBlue() < 60, "слева красный: " + left);
        assertTrue(right.getBlue() > 150 && right.getRed() < 60, "справа синий: " + right);

        // Насыщенность усилена: серовато-красный становится ярче красным, чёрный остаётся чёрным
        var vivid = ScreenSampler.vivid(new Color(180, 120, 120));
        assertTrue(vivid.getRed() - vivid.getGreen() > 60, vivid.toString());
        assertEquals(Color.BLACK, ScreenSampler.vivid(Color.BLACK));

        var places = List.of(new OpenRgb.Place(0.1, 0.5, false), new OpenRgb.Place(0.9, 0.5, false));
        var frame = Glow.frame(12, 0, places, Color.GREEN, Color.GREEN, 0, 100, true, 0);
        assertTrue(frame[0].getRed() > frame[0].getBlue() && frame[1].getBlue() > frame[1].getRed());
    }

    @Test
    void soundModeReactsToLevels() {
        assertTrue(AudioMeter.feed("0.800 0.200"));
        assertFalse(AudioMeter.feed("Exception: no audio device"), "ошибка — не уровни");
        assertEquals(1.0, AudioMeter.smooth(0.2, 1.0), "удар — сразу");
        assertTrue(AudioMeter.smooth(1.0, 0.0) > 0.7, "спад — плавный");

        // Лента: левый канал громкий — горит левый край, правый тихий — правый почти тёмный
        var dim = Glow.scale(Color.GREEN, 0.04);
        assertFalse(Glow.sound(0.05, 0.5, false, 0, Color.GREEN, Color.RED).equals(dim), "левый край горит");
        assertEquals(dim, Glow.sound(0.6, 0.5, false, 0, Color.GREEN, Color.RED), "правая середина — тихо");
        assertTrue(AudioMeter.script().contains("GetChannelsPeakValues"));
    }

    @Test
    void colorOrderLikeWled() {
        var red = Color.RED;
        assertEquals(red, LedColor.reorder(red, null));
        assertEquals(red, LedColor.reorder(red, "RGB"));
        // Устройство GRB читает первый байт как зелёный — значит, красное значение уходит вторым
        assertEquals(new Color(0, 255, 0), LedColor.reorder(red, "GRB"));
        assertEquals(new Color(30, 10, 20), LedColor.reorder(new Color(10, 20, 30), "BRG"));
        assertEquals(6, LedColor.ORDERS.size());
    }

    @Test
    void nightAndIdleDimTheLights() {
        var settings = new DevicePage.Settings();
        assertEquals(100, DevicePage.dimFor(settings, 3, 0), "ничего не включено — как есть");

        settings.nightOn = true;
        settings.nightFrom = 23;
        settings.nightTo = 8;
        settings.nightLevel = 20;
        assertEquals(20, DevicePage.dimFor(settings, 3, 0), "3 часа ночи — тусклее");
        assertEquals(20, DevicePage.dimFor(settings, 23, 0));
        assertEquals(100, DevicePage.dimFor(settings, 12, 0), "днём — полная");

        settings.idleMinutes = 10;
        assertEquals(0, DevicePage.dimFor(settings, 12, 11 * 60_000L), "хозяина нет 11 минут — темно");
        assertEquals(100, DevicePage.dimFor(settings, 12, 60_000L));
        assertEquals(0, DevicePage.dimFor(settings, 12, Long.MAX_VALUE), "экран заблокирован — темно");
        assertEquals(12, IdleWatch.parse("12 locked"));
        assertTrue(IdleWatch.parseLocked("12 locked"));
        assertFalse(IdleWatch.parseLocked("12"));

        // Таймер сна: от полной до нуля ровно за отведённое время
        assertEquals(100, DevicePage.sleepLevel(0, 60_000, 0));
        assertEquals(50, DevicePage.sleepLevel(0, 60_000, 30_000));
        assertEquals(1, DevicePage.sleepLevel(0, 60_000, 59_999), "до конца ещё не гаснет");
        assertEquals(0, DevicePage.sleepLevel(0, 60_000, 60_000));

        var live = new SignalRgb.Live(() -> 0);
        live.brightness = 80;
        live.dim = 50;
        assertEquals(40, live.effective());
    }

    @Test
    void openRgbStartsAtLogonWithoutAskingAgain() {
        var command = OpenRgbTask.command("C:\\Program Files\\OpenRGB\\OpenRGB.exe");
        assertEquals("\"C:\\Program Files\\OpenRGB\\OpenRGB.exe\" --server --startminimized", command);

        var script = OpenRgbTask.elevated(List.of("/Create", "/TN", OpenRgbTask.NAME, "/TR", command, "/RL", "HIGHEST"));
        assertTrue(script.startsWith("Start-Process -FilePath 'schtasks.exe'"), script);
        assertTrue(script.contains("-Verb RunAs"), "создание задачи — от администратора");
        // Кавычки вокруг пути с пробелом доходят до schtasks как \"…\"
        assertTrue(script.contains("'\"\\\"C:\\Program Files\\OpenRGB\\OpenRGB.exe\\\" --server --startminimized\"'"), script);
        assertTrue(script.contains("'\"V.I.R.U.S. OpenRGB\"'"), script);
    }

    @Test
    void eachDeviceCanHaveItsOwnMode() throws Exception {
        var got = fakeOpenRgb();
        var settings = new SignalRgb.Live(() -> 0);
        settings.mode = 3;                       // у всех — радужная волна
        settings.color = Color.RED;
        var animator = new RgbAnimator(settings, text -> { });
        animator.port = rgbServer.getLocalPort();
        animator.modes = java.util.Map.of("JONSBO CR-1000", 0);   // а у JONSBO — статичный красный
        animator.start("127.0.0.1");

        try {
            var deadline = System.currentTimeMillis() + 5000;

            while (got.stream().filter(p -> p.id() == OpenRgb.UPDATE_LEDS && p.device() == 1).count() < 5
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
        } finally {
            animator.stop();
        }

        var jonsbo = got.stream().filter(p -> p.id() == OpenRgb.UPDATE_LEDS && p.device() == 0).toList();
        var keyboard = got.stream().filter(p -> p.id() == OpenRgb.UPDATE_LEDS && p.device() == 1).toList();
        assertEquals(1, jonsbo.size(), "статичный режим — один кадр, без повторов");
        var body = ByteBuffer.wrap(jonsbo.getFirst().body()).order(ByteOrder.LITTLE_ENDIAN);
        body.getInt();
        body.getShort();
        assertEquals((byte) 255, body.get(), "JONSBO красный");
        assertTrue(keyboard.size() >= 5, "клавиатура играет волну");
    }

    @Test
    void solidOnlyDevicesFollowTheEffect() throws Exception {
        var got = fakeOpenRgb();
        var settings = new SignalRgb.Live(() -> 0);
        settings.mode = 2;                       // радуга: цвет меняется во времени
        settings.speed = 100;
        var animator = new RgbAnimator(settings, text -> { });
        animator.port = rgbServer.getLocalPort();
        animator.start("127.0.0.1");

        try {
            var deadline = System.currentTimeMillis() + 5000;

            while (got.stream().filter(p -> p.id() == OpenRgb.UPDATE_MODE && p.device() == 2).count() < 3
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
        } finally {
            animator.stop();
        }

        var modes = got.stream().filter(p -> p.id() == OpenRgb.UPDATE_MODE && p.device() == 2).toList();
        assertTrue(modes.size() >= 3, "плата без светодиодов переливается вместе со всеми: " + modes.size());
        assertFalse(java.util.Arrays.equals(modes.getFirst().body(), modes.getLast().body()), "цвет меняется");
    }

    @Test
    void sharedCanvasLaysDevicesSideBySide() {
        var fan = new OpenRgb.Device(0, "Fan", "охлаждение", 2);
        var ram = new OpenRgb.Device(1, "RAM", "память", 2);

        var apart = RgbAnimator.canvas(List.of(fan, ram), false, List.of());
        assertEquals(0.0, apart.get(1).getFirst().x(), 1e-9, "без холста каждое устройство — с начала");

        var shared = RgbAnimator.canvas(List.of(fan, ram), true, List.of());
        assertEquals(0.0, shared.get(0).getFirst().x(), 1e-9, "вентилятор — первая половина");
        assertEquals(0.5, shared.get(1).getFirst().x(), 1e-9, "память — вторая половина");

        var swapped = RgbAnimator.canvas(List.of(fan, ram), true, List.of("RAM", "Fan"));
        assertEquals(0.5, swapped.get(0).getFirst().x(), 1e-9, "порядок хозяина: вентилятор правее");
        assertEquals(0.0, swapped.get(1).getFirst().x(), 1e-9);
    }

    @Test
    void newEffectsMove() {
        var line = new java.util.ArrayList<OpenRgb.Place>();
        for (var i = 0; i < 40; i++) {
            line.add(new OpenRgb.Place(i / 40.0, 0.5, false));
        }

        for (var mode : List.of(14, 15, 16, 17)) {
            var a = Glow.frame(mode, 1.0, line, new Color(0x39FF8A), Color.BLUE, 0, 100, true, 0);
            var b = Glow.frame(mode, 1.9, line, new Color(0x39FF8A), Color.BLUE, 0, 100, true, 0);
            assertFalse(java.util.Arrays.equals(a, b), "режим " + mode + " движется");
        }

        assertEquals(new Color(0, 255, 0), Glow.shiftHue(Color.RED, 120));
    }

    @Test
    void temperatureColors() {
        assertEquals(62, GpuSensor.parse("62\r\n"));
        assertEquals(-1, GpuSensor.parse("NVIDIA-SMI has failed"));
        var cold = GpuSensor.color(35);
        var hot = GpuSensor.color(90);
        assertTrue(cold.getGreen() > 200 && cold.getRed() < 50, "холодная — зелёная: " + cold);
        assertEquals(Color.RED, hot, "горячая — красная");
        var warm = GpuSensor.color(65);
        assertTrue(warm.getRed() > 200 && warm.getGreen() > 150, "тёплая — жёлтая: " + warm);
    }

    @Test
    void everyModeIsInExactlyOneGroup() {
        var grouped = DevicePage.MODE_GROUPS.values().stream().flatMap(List::stream).toList();
        assertEquals(SignalRgb.MODES.size(), grouped.size(), "каждый режим — в группе, без повторов");
        assertEquals(SignalRgb.MODES.stream().map(SignalRgb.Mode::id).collect(java.util.stream.Collectors.toSet()),
                new java.util.HashSet<>(grouped));
    }

    @Test
    void windowsAccentIsReadFromRegistry() {
        var out = "\r\nHKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\DWM\r\n    AccentColor    REG_DWORD    0xff3a2bd4\r\n";
        // 0xAABBGGRR: красный d4, зелёный 2b, синий 3a
        assertEquals(new Color(0xd4, 0x2b, 0x3a), WindowsAccent.parse(out));
        assertEquals(null, WindowsAccent.parse("ERROR: The system was unable to find the specified registry key"));
    }

    @Test
    void idleIsCountedByAnyInput() {
        assertEquals(125, IdleWatch.parse("125\r"));
        assertEquals(-1, IdleWatch.parse("Add-Type : ошибка"));
        assertTrue(IdleWatch.script().contains("GetLastInputInfo"));
    }

    @Test
    void patternCanRunBackwardsAndRepeat() {
        var places = List.of(new OpenRgb.Place(0.25, 0.5, false), new OpenRgb.Place(0.75, 0.5, false));
        assertEquals(places, Glow.shape(places, false, 1), "без настроек — как есть");
        assertEquals(0.75, Glow.shape(places, true, 1).getFirst().x(), 1e-9, "обратно — зеркально");
        assertEquals(0.5, Glow.shape(places, false, 2).getFirst().x(), 1e-9, "масштаб 2 — узор вдвое чаще");
        assertTrue(Glow.positional(12) && Glow.positional(13), "экран и звук не трогаем");
        assertFalse(Glow.positional(3));
    }

    @Test
    void colorIsWrittenIntoDeviceMemory() throws Exception {
        var got = fakeOpenRgb();

        try (var rgb = new OpenRgb("127.0.0.1", rgbServer.getLocalPort())) {
            assertEquals(3, rgb.protocol(), "договорились о версии 3");
            var board = rgb.devices().get(2);
            assertTrue(board.solid().saveable());
            assertEquals(100, board.solid().brightnessMax(), "яркость режима прочитана");
            assertTrue(rgb.save(board, Color.RED));
        }

        var deadline = System.currentTimeMillis() + 3000;
        while (got.stream().noneMatch(p -> p.id() == OpenRgb.SAVE_MODE) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }

        var save = got.stream().filter(p -> p.id() == OpenRgb.SAVE_MODE).findFirst().orElseThrow();
        assertEquals(2, save.device());
    }

    @Test
    void oldOpenRgbStillWorks() throws Exception {
        fakeProtocol = 0;
        fakeOpenRgb();

        try (var rgb = new OpenRgb("127.0.0.1", rgbServer.getLocalPort())) {
            assertEquals(0, rgb.protocol(), "старый OpenRGB молчит — версия 0");
            var devices = rgb.devices();
            assertEquals(98, devices.get(1).leds());
            assertFalse(rgb.save(devices.get(2), Color.RED), "в версии 0 записи в память нет");
        }
    }

    @Test
    void eventsFlashTheLights() {
        var live = new SignalRgb.Live(() -> 0);
        var now = System.currentTimeMillis();
        assertEquals(0.0, live.flashLevel(now), "сигнала нет");

        live.flash(Color.RED);
        var middle = live.flashLevel(now + SignalRgb.Live.FLASH_MS / 6);
        assertTrue(middle > 0.9, "первый импульс — в полную силу: " + middle);
        assertEquals(0.0, live.flashLevel(now + SignalRgb.Live.FLASH_MS + 10), "сигнал закончился");

        var frame = new Color[] {Color.BLUE};
        assertEquals(Color.RED, RgbAnimator.overlay(frame, Color.RED, 1)[0]);
        assertEquals(Color.BLUE, RgbAnimator.overlay(frame, Color.RED, 0)[0]);
    }

    @Test
    void signalReachesSignalRgbEffect() {
        var live = new SignalRgb.Live(() -> 0);
        assertFalse(live.json().contains("flash"), "сигнала нет — и в ответе его нет");
        live.flash(Color.RED);
        assertTrue(live.json().contains("\"flash\":\"#ff0000\""), live.json());
        assertTrue(live.json().contains("\"flashLeft\":"), live.json());
    }

    @Test
    void previewPeeksAtHoveredMode() {
        var live = new SignalRgb.Live(() -> 0);
        live.mode = 0;
        var preview = new GlowPreview(live);
        assertEquals(0, preview.shown());
        preview.peek(6);
        assertEquals(6, preview.shown(), "навели на «Огонь» — видно огонь");
        assertEquals(0, live.mode, "но на железо ничего не ушло");
        preview.peek(-1);
        assertEquals(0, preview.shown());
    }

    @Test
    void gradientRunsFromFirstColorToSecond() {
        var a = new java.awt.Color(255, 0, 0);
        var b = new java.awt.Color(0, 0, 255);
        assertEquals(a, Glow.pixel(19, 0, 0.0, 0, a, b, 0));
        assertEquals(b, Glow.pixel(19, 5, 1.0, 0, a, b, 0));
        assertEquals(Glow.pixel(19, 0, 0.5, 0, a, b, 0), Glow.pixel(19, 9, 0.5, 0, a, b, 0), "градиент неподвижен");
    }

    @Test
    void mixingKeepsTheMiddleBright() {
        var middle = Glow.mix(java.awt.Color.RED, java.awt.Color.BLUE, 0.5);
        // В sRGB вышло бы 128 — после гамма-поправки почти темнота; в линейном свете ~186
        assertTrue(middle.getRed() > 170 && middle.getBlue() > 170, middle.toString());
        assertEquals(middle.getRed(), middle.getBlue());
        assertEquals(java.awt.Color.RED, Glow.mix(java.awt.Color.RED, java.awt.Color.BLUE, 0));
        assertEquals(java.awt.Color.BLUE, Glow.mix(java.awt.Color.RED, java.awt.Color.BLUE, 1));
        assertEquals(new java.awt.Color(40, 90, 200), Glow.mix(new java.awt.Color(40, 90, 200), new java.awt.Color(40, 90, 200), 0.3));
    }

    @Test
    void palettesAreDistinctPairs() {
        var names = new java.util.HashSet<String>();

        for (var palette : DevicePage.PALETTES) {
            assertTrue(names.add(palette.name()), "без повторов: " + palette.name());
            assertFalse(palette.a().equals(palette.b()), palette.name() + " — два разных цвета");
        }
    }

    @Test
    void screenColorsFlowBetweenSnapshots() {
        var before = java.awt.Color.BLACK;
        var now = java.awt.Color.WHITE;
        assertEquals(before, ScreenSampler.smooth(now, before, 0), "только пришёл снимок — ещё прошлый цвет");
        var half = ScreenSampler.smooth(now, before, 0.5);
        assertTrue(half.getRed() > 0 && half.getRed() < 255, half.toString());
        assertEquals(now, ScreenSampler.smooth(now, before, 1));
        assertEquals(now, ScreenSampler.smooth(now, null, 0), "первый снимок — сразу");
    }

    @Test
    void blackBarsOfMoviesAreIgnored() {
        // Фильм 21:9 на экране 16:9: сверху и снизу по 40 строк чёрного, картинка — оранжевая
        var image = new java.awt.image.BufferedImage(320, 180, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, 320, 180);
        g.setColor(new Color(230, 120, 20));
        g.fillRect(0, 40, 320, 100);
        g.dispose();

        assertEquals(40, ScreenSampler.detect(image)[0]);
        assertEquals(0, ScreenSampler.detect(image)[1]);

        for (var i = 0; i < 4; i++) {
            ScreenSampler.take(image);
        }

        var top = ScreenSampler.at(0.5, 0.0, false);
        assertTrue(top.getRed() > 150, "верхний край — цвет картинки, а не чёрная полоса: " + top);

        // Совсем чёрный экран — не полосы
        var black = new java.awt.image.BufferedImage(320, 180, java.awt.image.BufferedImage.TYPE_INT_RGB);
        assertEquals(0, ScreenSampler.detect(black)[0]);
    }

    @Test
    void lightsSettleDownOnExit() {
        var green = new Color(0, 200, 100);
        assertEquals(new Color(0, 100, 50), DevicePage.exitColor("ровный цвет", green, 50, true));
        assertEquals(Color.BLACK, DevicePage.exitColor("погасить", green, 100, true));
        assertEquals(Color.BLACK, DevicePage.exitColor("ровный цвет", green, 100, false), "была выключена — так и остаётся");
        assertNull(DevicePage.exitColor("оставить как есть", green, 100, true));
    }

    @Test
    void cpuLoadIsSmoothed() {
        // Один всплеск до 100% не красит всё в красный сразу
        var load = DevicePage.smoothLoad(0.1, 1.0);
        assertTrue(load > 0.1 && load < 0.5, String.valueOf(load));
        // Неизмеренное не сбивает
        assertEquals(0.4, DevicePage.smoothLoad(0.4, -1));
        assertEquals(0.4, DevicePage.smoothLoad(0.4, Double.NaN));

        // Долгая нагрузка доходит до своего значения
        var steady = 0.0;

        for (var i = 0; i < 20; i++) {
            steady = DevicePage.smoothLoad(steady, 0.8);
        }

        assertEquals(0.8, steady, 0.01);
    }

    @Test
    void soundAdaptsToVolume() {
        // Тихо играющая музыка: пик 0.15 — удар всё равно доходит до верха
        var peak = AudioMeter.MIN_PEAK;

        for (var i = 0; i < 50; i++) {
            peak = AudioMeter.track(peak, i % 10 == 0 ? 0.15 : 0.05);
        }

        assertEquals(1.0, AudioMeter.normalize(0.15, peak), 0.05, "удар на тихой громкости — во всю высоту");
        assertTrue(AudioMeter.normalize(0.05, peak) < 0.5, "между ударами — пониже");
        assertEquals(0, AudioMeter.normalize(0.004, peak), "шум в тишине — темно");
        assertTrue(AudioMeter.normalize(0.03, AudioMeter.MIN_PEAK) < 0.6, "тихий шорох не раздувается до максимума");

        // Пик забывается медленно, а не сразу
        assertTrue(AudioMeter.track(0.8, 0) > 0.79);
    }

    @Test
    void wakingUpRetakesTheDevices() {
        assertFalse(RgbAnimator.woke(33_000_000L), "обычный кадр");
        assertFalse(RgbAnimator.woke(2_000_000_000L), "подтормозило — не сон");
        assertTrue(RgbAnimator.woke(60_000_000_000L), "минута без кадров — компьютер спал");
    }

    @Test
    void idleCanDimInsteadOfOff() {
        var settings = new DevicePage.Settings();
        settings.idleMinutes = 10;
        settings.idleLevel = 30;
        assertEquals(30, DevicePage.dimFor(settings, 12, 11 * 60_000L), "в простое — притушено, а не темно");
        assertEquals(0, DevicePage.dimFor(settings, 12, Long.MAX_VALUE), "экран заблокирован — темно");

        settings.nightOn = true;
        settings.nightFrom = 23;
        settings.nightTo = 8;
        settings.nightLevel = 20;
        assertEquals(20, DevicePage.dimFor(settings, 2, 11 * 60_000L), "ночью в простое — не ярче ночного");
    }

    @Test
    void dimmingGlidesInsteadOfSnapping() {
        assertEquals(95, RgbAnimator.approach(100, 0, 100), 0.001, "за 0,1 с — только 5%");
        assertEquals(0, RgbAnimator.approach(100, 0, 5000), 0.001, "дошли — дальше не уходим");
        assertEquals(25, RgbAnimator.approach(20, 100, 100), 0.001, "и обратно так же плавно");
        assertEquals(30, RgbAnimator.approach(30, 30, 33), 0.001);
    }

    @Test
    void naturalLightFollowsTheClock() {
        assertEquals(6500, Glow.daylight(java.time.LocalTime.of(13, 0)), 1, "днём — дневной свет");
        assertEquals(2000, Glow.daylight(java.time.LocalTime.of(3, 0)), 1, "ночью — свеча");
        var evening = Glow.daylight(java.time.LocalTime.of(20, 30));
        assertTrue(evening > 2000 && evening < 3400, "вечером — тёплый: " + evening);

        var candle = Glow.kelvin(2000);
        assertTrue(candle.getRed() == 255 && candle.getBlue() < 30, "свеча — оранжевая: " + candle);
        var day = Glow.kelvin(6500);
        assertTrue(day.getRed() > 240 && day.getGreen() > 240 && day.getBlue() > 230, "днём — почти белый: " + day);
    }

    @Test
    void keyPressSendsAWave() {
        var press = 1_000_000L;
        long[] presses = {press};
        assertTrue(InputPulse.wave(presses, 0.5, press) > 0.9, "сразу после нажатия — вспышка в центре");
        assertTrue(InputPulse.wave(presses, 0.0, press) < 0.1, "до краёв ещё не дошла");
        assertTrue(InputPulse.wave(presses, 0.0, press + 430) > 0.2, "через полсекунды — у краёв");
        assertEquals(0, InputPulse.wave(presses, 0.5, press + 2000), "погасла");
        assertTrue(InputPulse.script().contains("GetLastInputInfo"));
    }

    @Test
    void rotationWalksCalmAndDynamicModes() {
        var rotation = DevicePage.rotation();
        assertFalse(rotation.contains(12), "«Экран» не входит — ему нужен свой повод");
        assertFalse(rotation.contains(21));
        assertEquals(rotation.get(1), DevicePage.nextInRotation(rotation.get(0)));
        assertEquals(rotation.getFirst(), DevicePage.nextInRotation(rotation.getLast()), "по кругу");
        assertEquals(rotation.getFirst(), DevicePage.nextInRotation(13), "был реагирующий — с начала");
    }

    @Test
    void devicesWithoutDirectModeArePaintedWhole() {
        var staticOnly = new OpenRgb.Mode(0, "Static", 1, 0, 0, 0, 1, 1, 0, 0, OpenRgb.COLORS_MODE_SPECIFIC);
        var rainbow = new OpenRgb.Mode(1, "Rainbow", 2, 0, 0, 0, 0, 0, 0, 0, 0);
        var direct = new OpenRgb.Mode(0, "Direct", 0, 0, 0, 0, 0, 0, 0, 0, OpenRgb.COLORS_PER_LED);

        // Память с 8 светодиодами, но без Direct: кадры она бы молча проглотила
        var memory = new OpenRgb.Device(0, "ENE DRAM", "память", 8, List.of(staticOnly, rainbow));
        assertFalse(memory.streams(), "поштучно не умеет");
        assertTrue(memory.paintable(), "но одним цветом — да");

        var gpu = new OpenRgb.Device(1, "GIGABYTE RTX", "видеокарта", 20, List.of(direct, staticOnly));
        assertTrue(gpu.streams());

        // Ни поштучно, ни одним цветом — честно «не умеет»
        var stubborn = new OpenRgb.Device(2, "Board", "материнская плата", 5, List.of(rainbow));
        assertFalse(stubborn.paintable());
    }

    @Test
    void wheelGoesToThePageWhenTheListCannotScroll() {
        assertFalse(Ui.canScroll(false, 0, 200, 200, 1), "список весь виден — крутим страницу");
        assertTrue(Ui.canScroll(true, 0, 200, 600, 1), "есть куда вниз — крутим список");
        assertFalse(Ui.canScroll(true, 400, 200, 600, 1), "дошли до низа — дальше страница");
        assertFalse(Ui.canScroll(true, 0, 200, 600, -1), "вверху и крутим вверх — страница");

        var gpu = new OpenRgb.Device(0, "GPU", "видеокарта", 20);
        assertTrue(DevicePage.sameDevices(List.of(gpu), List.of(gpu)));
        assertFalse(DevicePage.sameDevices(List.of(gpu), List.of(gpu, new OpenRgb.Device(1, "RAM", "память", 8))),
                "OpenRGB нашёл ещё — список обновляется");
    }

    @Test
    void ultronIsSteelWithRedEnergy() {
        var reds = 0;
        var greys = 0;

        for (var t = 0.0; t < 6; t += 0.25) {
            for (var x = 0.0; x <= 1; x += 0.05) {
                var c = Glow.ultron(t, x);
                assertTrue(c.getGreen() <= 90 && c.getBlue() <= 100, "без посторонних оттенков: " + c);

                if (c.getRed() > 200 && c.getGreen() < 40) {
                    reds++;
                } else if (Math.abs(c.getRed() - c.getGreen()) < 20 && c.getBlue() >= c.getRed()) {
                    greys++;
                }
            }
        }

        assertTrue(reds > 10, "есть красная энергия: " + reds);
        assertTrue(greys > 100, "основа — серая сталь: " + greys);
    }

    @Test
    void smartLifeLampsSpeakTuya() throws Exception {
        // Подпись облака — как у tinytuya (посчитано на Python)
        assertEquals("9AF3E82AD68E6CCD4AD861F718E75D445CE0298F9CD4C2D87E265CD17FC187CA",
                TuyaCloud.sign("secret", "abc", null, 1700000000000L, "/v1.0/token?grant_type=1"));
        assertTrue(TuyaCloud.light("dj") && TuyaCloud.light("dd") && !TuyaCloud.light("cz"));
        assertTrue(TuyaCloud.lightName("Smart LED 16 Smart LED") && !TuyaCloud.lightName("Розетка"));

        // Кадр 3.3: туда и обратно
        var key = "0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var sealed = Tuya.ecb(key, "{\"dps\":{\"20\":true}}".getBytes(java.nio.charset.StandardCharsets.UTF_8), true, true);
        var frame = Tuya.pack55(1, Tuya.CONTROL, sealed, null);
        assertEquals(0x000055AA, java.nio.ByteBuffer.wrap(frame).getInt());
        assertEquals("{\"dps\":{\"20\":true}}", new String(Tuya.ecb(key, Tuya.unpack55(frame, false, false), false, true),
                java.nio.charset.StandardCharsets.UTF_8));

        // Цвет: новые лампы — DP 20/21/24, старые — 1/2/5; чёрный — выключить
        var red = Tuya.light(Color.RED, true, true);
        assertEquals(true, red.get("20"));
        assertEquals("colour", red.get("21"));
        assertEquals("000003e803e8", red.get("24"));
        assertEquals(false, Tuya.light(Color.BLACK, true, true).get("20"));
        assertEquals("ff00000000ffff", Tuya.light(Color.RED, true, false).get("5"));

        // Лампа в настройках: туда и обратно; без ключа — не лампа
        var lamp = new TuyaLamps.Lamp("bf123", "Лампа", "0123456789abcdef", "192.168.1.5", "3.4");
        assertEquals(lamp, TuyaLamps.Lamp.fromJson(lamp.toJson()));
        assertNull(TuyaLamps.Lamp.fromJson(java.util.Map.of("id", "x")));
        assertTrue(TuyaLamps.same(new Color(10, 10, 10), new Color(12, 12, 12)));
        assertFalse(TuyaLamps.same(Color.RED, Color.BLUE));
    }

    @Test
    void smartLifeBluetoothLampsSpeakTuyaBle() throws Exception {
        // Пакеты сверены с открытой интеграцией tuya_ble (Python, тот же IV)
        var iv = new byte[16];

        for (var i = 0; i < 16; i++) {
            iv[i] = (byte) i;
        }

        var login = Tuya.md5("012345".getBytes(StandardCharsets.UTF_8));
        assertEquals("d6a9a933c8aafc51e55ac0662b6e4d4a", Tuya.hex(login).toLowerCase());
        assertEquals(List.of("00212004000102030405060708090a0b0c0d0e0f", "0135a7c0a89c84145e2ce517b648d9d45a"),
                TuyaBle.packets(1, TuyaBle.DEVICE_INFO, new byte[0], 0, login, 4, 2, iv).stream()
                        .map(p -> Tuya.hex(p).toLowerCase()).toList());
        var session = Tuya.md5(Tuya.concat("012345".getBytes(StandardCharsets.UTF_8), new byte[] {1, 2, 3, 4, 5, 6}));
        var pair = TuyaBle.pairing("uuid12345678", "0123456789abcdef", "bf0013fycpkdtvq1");
        var packets = TuyaBle.packets(2, TuyaBle.PAIR, pair, 0, session, 5, 3, iv);
        assertEquals(List.of("00513005000102030405060708090a0b0c0d0e0f", "0168ebd0e5c29ad68c81f68298f2887edd4307fb",
                "02b05a0b5c75154f2c362ddf9e203738f83bc9d4", "03af9dd43e123dba65ea9a7fbbed14c12a602e76", "041d9994621c16e4"),
                packets.stream().map(p -> Tuya.hex(p).toLowerCase()).toList());
        assertEquals(0x4b37, TuyaBle.crc16("123456789".getBytes(StandardCharsets.US_ASCII), 9));

        // Сборка из уведомлений и расшифровка — обратно то же сообщение
        var input = new TuyaBle.Input();
        byte[] whole = null;

        for (var packet : packets) {
            whole = input.feed(packet);
        }

        var message = TuyaBle.parse(whole, login, session);
        assertEquals(TuyaBle.PAIR, message.code());
        assertArrayEquals(pair, message.data());
        assertThrows(IOException.class, () -> TuyaBle.parse(Tuya.concat(new byte[] {5}, iv, new byte[32]), login, session));

        // Цвет: вкл (DP 20), режим «цвет» (21), цвет строкой (24)
        var data = TuyaBle.colour(Color.RED, java.util.Map.of());
        assertEquals(java.util.Map.of(20, TuyaBle.BOOL, 21, TuyaBle.ENUM, 24, TuyaBle.STRING), TuyaBle.dpTypes(data, 0));
        assertTrue(new String(data, StandardCharsets.US_ASCII).contains("000003e803e8"));
        assertEquals(java.util.Map.of(20, TuyaBle.BOOL), TuyaBle.dpTypes(TuyaBle.colour(Color.BLACK, java.util.Map.of()), 0));
        assertEquals(0xdc23aabbccddL, TuyaBle.address("dc:23:aa:bb:cc:dd"));
        assertTrue(TuyaBle.script(1).contains("00002b11") && TuyaBle.script(1).contains("[uint64]1"));
        assertNull(TuyaBle.Link.cleanLine("#< CLIXML"));
        assertEquals(List.of(new java.net.InetSocketAddress("127.0.0.1", 6743)),
                OpenRgb.parseListening("listen 0.0.0.0 6743\r\nчто-то ещё\nlisten 0.0.0.0 6743\n"));
        assertEquals("error Нет доступа", TuyaBle.Link.cleanLine("<Objs Version=\"1.1.0.1\"><S S=\"Error\">Нет доступа_x000D__x000A_</S></Objs>"));
        assertNull(TuyaBle.Link.cleanLine("<Objs Version=\"1.1.0.1\"><Obj S=\"progress\"></Obj></Objs>"));
        assertEquals("ready", TuyaBle.Link.cleanLine("ready "));
        var lamp = new TuyaLamps.Lamp("bf1", "Лампа", "0123456789abcdef", "", "3.3", false, "u", "dc23aabbccdd", true);
        assertEquals(lamp, TuyaLamps.Lamp.fromJson(lamp.toJson()));
    }

    @Test
    void adminClosesOnlyProgramsThatHoldScreensAndLighting() {
        var running = Admin.names("\"JONSBO.exe\",\"1\"\r\n\"TURZX Tray.exe\",\"2\"\n\"OpenRGB.exe\",\"3\"\n"
                + "\"SignalRgb.exe\",\"4\"\n\"MSI.CentralServer.exe\",\"5\"\n\"LightingService.exe\",\"6\"\n"
                + "\"javaw.exe\",\"7\"\n\"Discord.exe\",\"8\"\n\"msedge.exe\",\"9\"\n");
        assertEquals(List.of("JONSBO.exe", "TURZX Tray.exe"), Admin.matching(Admin.SCREEN_HOGS, running));
        assertEquals(List.of("SignalRgb.exe", "MSI.CentralServer.exe", "LightingService.exe"),
                Admin.matching(Admin.RGB_HOGS, running));
    }

    @Test
    void standFirmwareIsBundledAndParsedForFlashing() throws Exception {
        var image = StandFlasher.bundled();
        assertTrue(image.length > 1024 && image.length < StandFlasher.MAX, "прошивка на месте и влезает в Nano");
        assertEquals(0, image.length % StandFlasher.PAGE, "пишем целыми страницами");
        assertEquals(0x0c, image[0] & 0xff, "в начале — таблица прерываний (jmp)");
        assertEquals(0x94, image[1] & 0xff);

        var small = StandFlasher.image(":0400000001020304F2\n:00000001FF\n");
        assertEquals(StandFlasher.PAGE, small.length);
        assertEquals(4, small[3]);
        assertEquals((byte) 0xff, small[4], "пустое — как стёртая флешка");
        assertThrows(IllegalArgumentException.class, () -> StandFlasher.image(":0400000001020304F3\n"));
        assertTrue(StandFlasher.say("noport").contains("CH340"));
        assertTrue(StandFlasher.say("progress 50").contains("50%"));
        assertNull(StandFlasher.say("что-то"));
    }

    @Test
    void wallAndMicCanHaveTheirOwnLight(@org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        var glow = new SignalRgb.Live(() -> 0);
        glow.on = true;
        glow.mode = 3;
        glow.color = java.awt.Color.GREEN;
        glow.brightness = 80;
        glow.dim = 50;

        var follow = new DevicePage.OwnLight();
        var same = DevicePage.look(follow, glow, false);
        assertEquals(3, same.mode());
        assertEquals(java.awt.Color.GREEN, same.color());
        assertEquals(40, same.brightness(), "как вся подсветка — с её яркостью и ночью");

        var own = new DevicePage.OwnLight();
        own.follow = false;
        own.mode = 0;
        own.color = java.awt.Color.RED;
        own.brightness = 100;
        var mine = DevicePage.look(own, glow, false);
        assertEquals(0, mine.mode());
        assertEquals(java.awt.Color.RED, mine.color());
        assertEquals(50, mine.brightness(), "своя яркость, но ночное приглушение действует");
        assertFalse(DevicePage.look(own, glow, true).on(), "«Погасить всё» гасит и свою");
        own.on = false;
        assertFalse(DevicePage.look(own, glow, false).on());

        // Сохраняется и читается обратно
        var settings = DevicePage.Settings.load(folder.resolve("device.json"));
        settings.micLight = own;
        settings.save();
        var again = DevicePage.Settings.load(folder.resolve("device.json"));
        assertFalse(again.micLight.follow);
        assertEquals(java.awt.Color.RED, again.micLight.color);
        assertTrue(again.wall.follow, "у стены — как вся подсветка");
    }

    @Test
    void standGaugeSaysWhatIsGoingOn() {
        assertEquals("Подставка выключена", StandGauge.title(false, true, true, false));
        assertEquals("Плата не на связи", StandGauge.title(true, false, false, false));
        assertEquals("Подставка свободна", StandGauge.title(true, true, false, false));
        assertEquals("Фигурка на подставке", StandGauge.title(true, true, true, false));
        assertTrue(StandGauge.title(true, true, true, true).contains("спит"));
    }

    @Test
    void standNotFoundExplainsWhy() {
        assertTrue(SleepStand.notFound("").contains("подключи Arduino"));
        assertTrue(SleepStand.notFound("COM5 — молчит").contains("Прошить плату"));
        assertTrue(SleepStand.notFound("COM5 — не открылся: Access denied").contains("занят"));
        assertTrue(SleepStand.notFound("COM5 — пишет не то: «hello»").contains("другая прошивка"));
        assertTrue(SleepStand.script().contains("$reset"), "сперва слушаем без перезапуска платы");
    }

    @Test
    void sleepStandFallsAsleepOnlyWhenFigurineStaysPut() {
        assertEquals(new SleepStand.Reading(412, false), SleepStand.parse("VIRUS-STAND 412 0"));
        assertEquals(new SleepStand.Reading(-1, true), SleepStand.parse("VIRUS-STAND -1 1\r"));
        assertNull(SleepStand.parse("мусор"));
        var stand = new SleepStand(text -> { });
        stand.threshold(250);
        var empty = new SleepStand.Reading(3, false);
        var figure = new SleepStand.Reading(405, false);
        assertNull(stand.feed(empty, 0));
        assertNull(stand.feed(figure, 1000), "только поставили");
        assertNull(stand.feed(empty, 1500), "задели и сняли — не считается");
        assertNull(stand.feed(figure, 2000));
        assertNull(stand.feed(figure, 3500));
        assertEquals(Boolean.TRUE, stand.feed(figure, 4100), "простояла 2 с — спать");
        assertNull(stand.feed(figure, 6000), "уже спит");
        assertNull(stand.feed(empty, 7000));
        assertEquals(Boolean.FALSE, stand.feed(empty, 9100), "убрали — просыпаться");
        assertTrue(new SleepStand.Reading(-1, true).placed(250, 20), "контакт (метка, кнопка) — тоже стоит");
        assertEquals(new SleepStand.Reading(-1, false, 37), SleepStand.parse("VIRUS-STAND -1 0 37"));
        assertTrue(SleepStand.parse("VIRUS-STAND -1 0 37").placed(250, 20), "магнит сильнее порога — стоит");
        assertFalse(SleepStand.parse("VIRUS-STAND -1 0 2").placed(250, 20), "без фигурки поле почти 0");
        assertEquals("381b4222-f694-41f0-9685-ff5bb260df2e",
                Power.guid("GUID схемы питания: 381b4222-f694-41f0-9685-ff5bb260df2e  (Сбалансированная)"));
        assertTrue(DevicePage.class.getResourceAsStream("virus_stand.ino") != null, "прошивка лежит в программе");
    }

    @Test
    void musicPresenceComesFromItsWindowsZip(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var json = "{\"assets\":[{\"name\":\"musicpresence-2.3.6-windows-x64-installer.exe\",\"browser_download_url\":\"a\"},"
                + "{\"name\":\"musicpresence-2.3.6-windows-x64.zip\",\"browser_download_url\":\"b\"}]}";
        assertEquals("b", MusicPresence.zipUrl(json));
        assertNull(MusicPresence.exe(dir));
        var app = java.nio.file.Files.createDirectories(dir.resolve("app/Music Presence"));
        java.nio.file.Files.writeString(app.resolve("uninstall-presence.exe"), "");
        java.nio.file.Files.writeString(app.resolve("Music Presence.exe"), "");
        assertEquals("Music Presence.exe", MusicPresence.exe(dir).getFileName().toString());
    }

    @Test
    void mainScreenModesAllRender() {
        var track = new MediaNow.Track("Песня", "Группа", "Альбом", true, 0, 200_000, 0, null);

        for (var mode : MainScreen.MODES) {
            var image = MainScreen.render(mode.id(), 640, 480, java.util.Map.of(), track, 0.3, 1_000);
            assertEquals(640, image.getWidth(), mode.id());
            assertEquals(480, image.getHeight(), mode.id());
        }

        assertTrue(ClaudeMascot.greeting(10_500) && !ClaudeMascot.greeting(15_000), "машет первые 2,6 с каждых 10 с");
        assertEquals(100, MainScreen.period("claude", null), "Клоду — плавно, но не быстрее, чем успевает экран");
        var frame = MainScreen.render("processes", 640, 480, java.util.Map.of(), null, 0, 0);
        assertTrue(MainScreen.intro(frame, "processes", 1000, 1000), "при запуске Клод здоровается");
        assertFalse(MainScreen.intro(frame, "processes", ClaudeMascot.INTRO_MS + 1, 1000), "и больше не появляется");
        assertFalse(MainScreen.intro(frame, "claude", 1000, 1000), "в режиме «Клод» он и так на сцене");
        assertEquals("Фоновые процессы", MainScreen.title("нет такого"));

        // Каждый танец на каждой сцене рисуется, «по очереди» перебирает танцы и сцены
        for (var dance : ClaudeMascot.DANCES) {
            for (var scene : ClaudeScenes.SCENES) {
                assertEquals(160, MainScreen.claude(160, 120, dance.id(), scene.id(), 1_700_000_000_000L).getWidth());
            }
        }

        assertEquals("classic", ClaudeMascot.current("auto", 0));
        assertEquals("kwikflip", ClaudeMascot.current("auto", ClaudeMascot.DANCE_TURN_MS));
        assertEquals(0, ClaudeMascot.kwikFrame(0), "Kwik Flip начинается с пинка");
        assertEquals(1, ClaudeMascot.kwikFrame(3 * ClaudeMascot.KWIK_FRAME_MS), "главная поза держится три кадра");
        assertEquals(0, ClaudeMascot.kwikFrame(20 * ClaudeMascot.KWIK_FRAME_MS), "цикл — 20 кадров при 12 к/с");
        assertEquals("dab", ClaudeMascot.current("dab", 123));
        assertEquals("stage", ClaudeScenes.current("auto", 0));
    }

    @Test
    void stripsShowMusicGameOrIdle() {
        var media = new MediaNow();
        assertNull(media.now());
        media.accept("{\"title\":\"Песня\",\"artist\":\"Группа\",\"album\":\"Альбом\",\"playing\":true,\"position\":1000,\"duration\":200000}");
        var track = media.now();
        assertEquals("Песня", track.title());
        assertTrue(track.position(track.at() + 5000) >= 6000, "позиция тикает, пока играет");
        media.accept("none");
        assertNull(media.now());
        assertEquals("1:02:05", ActivityBoard.time(3_725_000));
        assertEquals("https://x/600x600bb.jpg", MediaNow.artwork("{\"results\":[{\"artworkUrl100\":\"https://x/100x100bb.jpg\"}]}"));
        assertNull(MediaNow.artwork("{\"results\":[]}"));
        assertEquals("3:34", ActivityBoard.time(214_000));

        var games = GameNow.parse("[{\"id\":\"42\",\"name\":\"Игра\",\"icon\":\"abc\",\"executables\":["
                + "{\"is_launcher\":false,\"name\":\"bin/MyGame.exe\",\"os\":\"win32\"},"
                + "{\"is_launcher\":true,\"name\":\"mylauncher.exe\",\"os\":\"win32\"},"
                + "{\"is_launcher\":false,\"name\":\"game.exe\",\"os\":\"win32\"}]}]");
        assertEquals("Игра", games.get("mygame.exe").name());
        assertNull(games.get("mylauncher.exe"), "лаунчер — не игра");
        assertNull(games.get("game.exe"), "слишком общее имя");

        for (var image : List.of(ActivityBoard.idle(640, 180, 0), ActivityBoard.music(640, 180, track, 0),
                ActivityBoard.game(640, 180, new GameNow.Game("42", "Игра", "", 0), null, 1000))) {
            assertEquals(640, image.getWidth());
            assertEquals(180, image.getHeight());
        }
    }

    @Test
    void turzxStripFrameMatchesJonsbo() {
        // Как в записи USB программы JONSBO: 720 блоков по 512 байт, номер блока с 1 старшим байтом вперёд
        var image = new java.awt.image.BufferedImage(640, 180, java.awt.image.BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 179, 0x112233);
        image.setRGB(1, 179, 0xAABBCC);
        var frame = CaseScreens.stripFrame(image, 100);
        assertEquals(720 * 512, frame.length);
        assertEquals("aa550000000000000000020001000000000000000000000000000000000000bb",
                Tuya.hex(java.util.Arrays.copyOfRange(frame, 0, 32)).toLowerCase());
        assertEquals("aa550000000000000000020100000000000000000000000000000000000000bb",
                Tuya.hex(java.util.Arrays.copyOfRange(frame, 255 * 512, 255 * 512 + 32)).toLowerCase());
        // Первая точка — левый нижний угол, байты BGR; столбец 180 точек снизу вверх, потом следующий
        assertEquals("332211", Tuya.hex(java.util.Arrays.copyOfRange(frame, 32, 35)).toLowerCase());
        var second = 32 + 180 * 3 - 160 * 3 + 512 + 0;
        assertEquals("ccbbaa", Tuya.hex(java.util.Arrays.copyOfRange(frame, second, second + 3)).toLowerCase());
        assertEquals("TURZX 3.38″ полоса", CaseScreens.model(0x43a8, 0x0e61).name());
        assertTrue(CaseScreens.strip(0x43a8, 0x0e61) && !CaseScreens.strip(0x1cbe, 0x0035));
    }

    @Test
    void telegramProxyFromFlowsealRelease(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var json = "{\"tag_name\":\"v1.6.2\",\"assets\":[{\"name\":\"TgWsProxy_windows_7_64bit.exe\",\"browser_download_url\":\"a\"},"
                + "{\"name\":\"TgWsProxy_windows.exe\",\"browser_download_url\":\"b\"},"
                + "{\"name\":\"TgWsProxy_windows_arm64.exe\",\"browser_download_url\":\"c\"}]}";
        assertEquals("b", TgProxy.parseRelease(json, false).url());
        assertEquals("c", TgProxy.parseRelease(json, true).url());
        assertEquals("tg://proxy?server=127.0.0.1&port=1443&secret=dd00ff", TgProxy.link("0.0.0.0", 1443, "00ff"));
        var proxy = new TgProxy(home);
        var link = proxy.link();
        assertTrue(link.matches("tg://proxy\\?server=127\\.0\\.0\\.1&port=1443&secret=dd[0-9a-f]{32}"), link);
        assertEquals(link, proxy.link(), "секрет не меняется от раза к разу");
        assertTrue(java.nio.file.Files.exists(proxy.data().resolve(".first_run_done_mtproto")));
    }

    @Test
    void zapretCoversDiscordYoutubeAndTelegram() {
        var text = Zapret.withBlock("# мои\nexample.org\n", List.of("discord.com", "t.me"));
        assertTrue(text.startsWith("# мои\nexample.org\n" + Zapret.BEGIN + "\ndiscord.com\nt.me\n" + Zapret.END));
        // Повторно — блок заменяется, а не копится; свои строки целы
        var again = Zapret.withBlock(text + "my.site\n", List.of("youtube.com"));
        assertEquals("# мои\nexample.org\nmy.site\n" + Zapret.BEGIN + "\nyoutube.com\n" + Zapret.END + "\n", again);
        assertEquals("# мои\n", Zapret.withBlock("# мои\n" + Zapret.BEGIN + "\nx\n" + Zapret.END + "\n", List.of()));
        var props = new java.util.Properties();
        assertEquals(List.of("Discord", "YouTube", "Telegram"), Zapret.chosen(props).stream().map(Zapret.Target::title).toList());
        assertEquals(List.of("--wf-tcp=80,443", "--hostlist=C:\\Program Files\\VIRUS-zapret\\lists\\a b.txt", "--new"),
                Zapret.split("--wf-tcp=80,443  --hostlist=\"C:\\Program Files\\VIRUS-zapret\\lists\\a b.txt\" --new"));
        props.setProperty("targets", "telegram");
        assertTrue(Zapret.chosen(props).getFirst().ips().contains("149.154.160.0/20"));
    }

    @Test
    void bluetoothLampsSpeakElkBledom() {
        assertArrayEquals(new byte[] {0x7e, 0x00, 0x05, 0x03, (byte) 0xff, 0x00, 0x00, 0x00, (byte) 0xef},
                BleLamps.frame(255, 0, 0), "красный — как в открытом описании протокола");
        assertEquals("255 0 0", BleLamps.command(Color.RED));
        assertTrue(BleLamps.NAMES.matcher("ELK-BLEDOM").find());
        assertTrue(BleLamps.NAMES.matcher("ELK-LAMPL").find());
        assertTrue(BleLamps.NAMES.matcher("MELK-OF10").find());
        assertFalse(BleLamps.NAMES.matcher("JBL Flip 5").find());
        assertTrue(BleLamps.describe("found ELK-LAMPL, ELK-LAMPL").contains("подключены"));
        assertTrue(BleLamps.describe("none").contains("Lotus"));
        assertNull(BleLamps.describe("какая-то служебная строка"));
        assertTrue(BleLamps.script().contains("0000fff3") && !BleLamps.script().contains("%NAMES%"));
    }

    @Test
    void caseScreenCommandsFollowTheTurzxProtocol() throws Exception {
        var packet = CaseScreens.header(CaseScreens.SHOW_JPEG, CaseScreens.be32(123456), 0x01020304);
        assertEquals(512, packet.length);
        assertEquals((byte) 0xa1, packet[510]);
        assertEquals((byte) 0x1a, packet[511]);

        var plain = CaseScreens.open(packet);
        assertEquals(101, plain[0] & 0xff, "команда");
        assertEquals(0x1a, plain[2] & 0xff);
        assertEquals(0x6d, plain[3] & 0xff);
        assertEquals(0x04, plain[4] & 0xff, "время — младшим байтом вперёд");
        assertEquals(123456, java.nio.ByteBuffer.wrap(plain, 8, 4).getInt(), "размер картинки — старшим вперёд");

        var reply = new byte[64];
        System.arraycopy("turzx_0001_0015".getBytes(), 0, reply, 8, 15);
        assertEquals("turzx_0001_0015", CaseScreens.firmware(reply));

        var pattern = CaseScreens.testPattern(320, 480, "1cbe:0035");
        assertTrue(CaseScreens.jpeg(pattern).length < 1024 * 1024);
        assertEquals(0x11, CaseScreens.sampling(CaseScreens.jpeg(pattern)), "цвет без прореживания — 4:4:4, как у turzx-linux");
    }

    @Test
    void caseBoardShowsProcessIconsByState() {
        var states = java.util.Map.of("discord", "run", "parody", "error", "test-server", "start");
        var landscape = ScreenBoard.render(480, 320, states);
        var portrait = CaseScreens.rotate(landscape, 90);
        assertEquals(320, portrait.getWidth(), "повернули под экран, стоящий боком");
        assertEquals(480, portrait.getHeight());

        // Состояние → цвет: выключен серый, запускается жёлтый, работает зелёный, ошибка красная
        assertEquals("off", ScreenBoard.status(ManagedProcess.State.STOPPED, 0, false));
        assertEquals("start", ScreenBoard.status(ManagedProcess.State.RUNNING, 3_000, false), "только запустился");
        assertEquals("run", ScreenBoard.status(ManagedProcess.State.RUNNING, 60_000, false));
        assertEquals("error", ScreenBoard.status(ManagedProcess.State.RUNNING, 60_000, true), "ошибка в консоли");
        assertEquals("error", ScreenBoard.status(ManagedProcess.State.FAILED, 0, false));
        assertEquals(ScreenBoard.RUN, ScreenBoard.color("run"));

        // Иконка Discord зелёная там, где процесс работает: в центре первой плитки есть зелёный
        var green = 0;
        for (var x = 40; x < 200; x++) {
            for (var y = 40; y < 140; y++) {
                var c = new java.awt.Color(landscape.getRGB(x, y));
                if (c.getGreen() > 200 && c.getRed() < 100) {
                    green++;
                }
            }
        }
        assertTrue(green > 200, "иконка Discord горит зелёным: " + green);
    }

    @Test
    void zapretStrategyBecomesServiceCommand() throws Exception {
        var bat = String.join("\r\n",
                "@echo off",
                "call service.bat status_zapret",
                "set \"BIN=%~dp0bin\\\"",
                "start \"zapret: %~n0\" /min \"%BIN%winws.exe\" --wf-tcp=80,443,%GameFilterTCP% --wf-udp=443,%GameFilterUDP% ^",
                "--filter-udp=443 --hostlist=\"%LISTS%list-general.txt\" --dpi-desync=fake --new ^",
                "--filter-tcp=%GameFilterTCP% --dpi-desync-fake-unknown-udp=\"%BIN%ACTIVE_GAME_UDP.bin\"",
                "echo done");
        var app = java.nio.file.Path.of("C:\\Program Files\\VIRUS-zapret");
        var off = Zapret.arguments(bat, app, "disabled");
        assertTrue(off.startsWith("--wf-tcp=80,443,12 --wf-udp=443,12"), off);
        assertTrue(off.contains("--hostlist=\"C:\\Program Files\\VIRUS-zapret\\lists\\list-general.txt\""), off);
        assertFalse(off.contains("echo"), "строка после ^-продолжений не попадает");
        assertTrue(Zapret.arguments(bat, app, "all").contains("--filter-tcp=1024-65535"));
        assertTrue(Zapret.arguments(bat, app, "udp").contains("--wf-tcp=80,443,12"));

        assertTrue(Zapret.newer("1.10.4", "1.9.9"));
        assertFalse(Zapret.newer("1.10.4", "1.10.4"));
        assertTrue(Zapret.newer("1.10.4", ""));
        assertTrue(Zapret.strategyOrder("general.bat") < Zapret.strategyOrder("general (ALT).bat"));
        assertTrue(Zapret.strategyOrder("general (ALT2).bat") < Zapret.strategyOrder("general (ALT10).bat"));

        var release = Zapret.parseRelease("{\"tag_name\":\"1.10.4\",\"assets\":[{\"name\":\"zapret.rar\",\"browser_download_url\":\"r\"},"
                + "{\"name\":\"zapret-discord-youtube-1.10.4.zip\",\"browser_download_url\":\"https://x/z.zip\"}]}");
        assertEquals("https://x/z.zip", release.zip());
        assertTrue(Zapret.keeperScript().contains("Start-Service"));
        var explain = Zapret.startOrExplain("--wf-tcp=80 --hostlist=\"C:\\x it's.txt\"");
        assertTrue(explain.contains("WinDivert64.sys") && explain.contains("it''s"), "кавычка в аргументах экранирована для PowerShell");
        assertTrue(Zapret.defaultSpec().supervised(), "останавливается словом stop — смотритель гасит службу");
    }

    @Test
    void openRgbIsNotStartedTwice() {
        assertTrue(DevicePage.listsOpenRgb("OpenRGB.exe                  12345 Console    1    210 000 K"));
        assertFalse(DevicePage.listsOpenRgb("INFO: No tasks are running which match the specified criteria."));
    }

    @Test
    void maonoMicPacketsMatchPd200xProtocol() {
        // Как build() в pd200x-linux: 4B C4 len 00 00 03 (addr value)… csum
        var packet = MaonoMic.packet(MaonoMic.COLOUR, 4);
        assertEquals(64, packet.length);
        assertEquals(0x4B, packet[0] & 0xff);
        assertEquals(0xC4, packet[1] & 0xff);
        assertEquals(11, packet[2] & 0xff, "длина: 7 + 2 слова × 2 байта");
        assertEquals(3, packet[5] & 0xff, "запись");
        assertEquals(0x38, packet[6] & 0xff);
        assertEquals(0x20, packet[7] & 0xff);
        assertEquals(4, packet[8] & 0xff);
        var sum = 0;
        for (var i = 1; i <= 9; i++) {
            sum += packet[i] & 0xff;
        }
        var check = (packet[10] & 0xff) | (packet[11] & 0xff) << 8;
        assertEquals(0, (sum + check) & 0xFFFF, "контрольная сумма сходится");
        assertEquals(0, packet[12], "дальше нули до 64 байт");

        assertEquals(MaonoMic.RED, MaonoMic.nearest(new Color(255, 20, 20), false));
        assertEquals(MaonoMic.GREEN, MaonoMic.nearest(new Color(0x39, 0xFF, 0x8A), false));
        assertEquals(MaonoMic.BLUE, MaonoMic.nearest(new Color(0x20, 0x50, 0xFF), false));
        assertEquals(MaonoMic.WHITE, MaonoMic.nearest(new Color(230, 230, 235), false));
        assertEquals(MaonoMic.PINK, MaonoMic.nearest(new Color(0xFF, 0x30, 0xB0), false));
        assertEquals(MaonoMic.RAINBOW, MaonoMic.nearest(Color.RED, true));
    }

    @Test
    void eachLampModelGetsItsOwnCommands() {
        // ELK-BLEDOB: цвет 7e 07 05 03 R G B 0a ef — как в models.json проекта elkbledom
        var bledob = BleLamps.model("ELK-BLEDOB");
        assertEquals("ELK-BLEDOB", bledob.prefix());
        assertArrayEquals(new byte[] {0x7e, 0x07, 0x05, 0x03, (byte) 255, 0, 10, 0x0a, (byte) 0xef},
                BleLamps.colorFrame(bledob, 255, 0, 10));
        // У LED- порядок R B G
        assertArrayEquals(new byte[] {0x7e, 0x07, 0x05, 0x03, 1, 3, 2, 0, (byte) 0xef},
                BleLamps.colorFrame(BleLamps.model("LED-1234"), 1, 2, 3));
        // Обычная ELK-BLEDOM — прежний формат
        assertArrayEquals(new byte[] {0x7e, 0x00, 0x05, 0x03, 9, 8, 7, 0, (byte) 0xef},
                BleLamps.colorFrame(BleLamps.model("ELK-BLEDOM"), 9, 8, 7));
        assertTrue(BleLamps.script().contains("@{ p = 'ELK-BLEDOB'") && !BleLamps.script().contains("%MODELS%"));
        assertArrayEquals(new int[] {126, 4, 1, 100, 1, 255, 2, 1, 239}, bledob.bright(), "яркость BLEDOB — её формат");
    }

    @Test
    void screensAreRecognisedByTheirCode() throws Exception {
        assertEquals(480, CaseScreens.model(0x1cbe, 0x0088).width());
        assertEquals(1920, CaseScreens.model(0x1cbe, 0x0088).height());
        var guess = CaseScreens.model(0x1cbe, 0x0035);
        assertEquals(640, guess.width(), "по фото: 320×480 заняла левую половину");
        assertEquals(480, guess.height());
        assertFalse(guess.exact(), "3,5″ — по коду, не проверено");
        assertNull(CaseScreens.model(0x43a8, 0x0e62), "чужой производитель — не угадываем");

        // PNG с прозрачностью и подписью PNG
        var png = CaseScreens.png(CaseScreens.testPattern(320, 480, "x"));
        assertEquals((byte) 0x89, png[0]);
        assertEquals('P', png[1]);
        assertTrue(png.length < 1024 * 1024);
    }

    @Test
    void chosenBluetoothDevicesAreMatchedByName() {
        assertEquals(List.of("ELK-BLEDOB", "MELK-OA10"), BleLamps.devices("dev MELK-OA10\ndev ELK-BLEDOB\nnone\ndev ELK-BLEDOB\ndev  \n"));
        assertTrue(BleLamps.script(List.of("LotusBar 1", "It's")).contains("$d.Name -in @('LotusBar 1', 'It''s')"));
        assertTrue(BleLamps.script().contains("$d.Name -match '^(ELK"), "без выбора — по виду имени");
    }
}
