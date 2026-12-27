// TMUH - TiVo Mini Upgrade Helper (TE3 -> TE4 and back)
// Copyright (C) 2026 the TMUH contributors
// SPDX-License-Identifier: GPL-3.0-or-later
//
// This program is free software: you can redistribute it and/or modify it under the terms of the GNU General
// Public License as published by the Free Software Foundation, either version 3 of the License, or (at your
// option) any later version. It is distributed WITHOUT ANY WARRANTY; see the LICENSE file for details.
//
// Not affiliated with, endorsed by, or supported by TiVo or Xperi.

package tmuh;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Receives the Mini browser's outbound Opera Dragonfly ("scope") connection, started by
 * tivo_browser_args=--dragonfly=PC:PORT, and logs what the browser reports:
 *  - http-logger: every request the browser makes (any host, not only this proxy) and the response status
 *  - console-logger: page errors, CSS/network errors
 * Protocol: STP/0 greeting (UTF-16BE) -> "*enable stp-1" -> STP/1 binary frames with JSON payloads.
 */
final class DragonflyLog {
    private final Consumer<String> log;
    private ServerSocket server;
    private int port;

    DragonflyLog(Consumer<String> log) { this.log = log; }

    synchronized void start(int port) throws IOException {
        if (server != null && this.port == port) return;
        stop();
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress("0.0.0.0", port));
        server = s;
        this.port = port;
        Thread t = new Thread(() -> acceptLoop(s), "dragonfly-accept");
        t.setDaemon(true);
        t.start();
        log.accept("Debug: waiting for the Mini browser's debugger connection on TCP " + port);
    }

    synchronized void stop() {
        if (server != null) {
            try { server.close(); } catch (IOException ignored) { }
            server = null;
        }
    }

    private void acceptLoop(ServerSocket s) {
        while (!s.isClosed()) {
            try {
                Socket c = s.accept();
                Thread t = new Thread(() -> session(c), "dragonfly");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    // ------------------------------------------------------------------ session

    private int tag;
    private final Map<Integer, String> pendingName = new HashMap<>();
    /** request ids of our own debug-log posts, so their responses can be hidden too */
    private final java.util.Set<Object> ownRequests = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private void session(Socket c) {
        String who = c.getInetAddress().getHostAddress();
        log.accept("[debug] browser debugger connected from " + who);
        try (Socket sock = c) {
            sock.setSoTimeout(0);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            // STP/0: "<len> <text>" in UTF-16BE; we reply "*enable stp-1"
            String greet = readStp0(in);
            log.accept("[debug] " + greet.replace("\n", " ").trim());
            writeStp0(out, "*enable stp-1");
            byte[] want = "STP/1\n".getBytes(StandardCharsets.ISO_8859_1);
            int m = 0;
            while (m < want.length) {
                int b = in.read();
                if (b < 0) throw new IOException("closed before STP/1");
                m = (b == want[m]) ? m + 1 : (b == want[0] ? 1 : 0);
            }

            send(out, "scope", 3, "[\"json\"]", "Connect");
            send(out, "scope", 5, "[\"console-logger\"]", "Enable console-logger");
            send(out, "scope", 5, "[\"http-logger\"]", "Enable http-logger");
            // events are only reported for windows that pass the window-manager filter: let all windows through
            send(out, "scope", 5, "[\"window-manager\"]", "Enable window-manager");
            send(out, "window-manager", 3, "[1,[],[\"*\"]]", "window filter");

            while (true) {
                Msg msg = readStp1(in);
                if (msg == null) break;
                handle(msg);
            }
        } catch (IOException e) {
            // connection ended
        }
        log.accept("[debug] browser debugger disconnected (browser closed)");
    }

    private void handle(Msg msg) {
        String name = msg.tag != 0 ? pendingName.remove(msg.tag) : null;
        if (msg.type == 2 || msg.type == 4) {   // response / error to our commands
            if (msg.type == 4) log.accept("[debug] " + name + " failed: " + shorten(msg.payload, 200));
            return;
        }
        if (msg.type != 3) return;
        if ("http-logger".equals(msg.service)) {
            logHttp(msg);
        } else if ("console-logger".equals(msg.service)) {
            logConsole(msg.payload);
        } else if ("window-manager".equals(msg.service)) {
            logWindow(msg);
        } else {
            log.accept("[debug] " + msg.service + " event " + msg.command + ": " + shorten(msg.payload, 300));
        }
    }

    /** http-logger events: payload [requestID, windowID, time, headerText]. */
    private void logHttp(Msg msg) {
        try {
            java.util.List<?> p = (java.util.List<?>) Json.parse(msg.payload);
            String hdr = String.valueOf(p.get(p.size() - 1));
            String[] lines = hdr.split("\r?\n");
            String first = lines.length > 0 ? lines[0].trim() : "";
            Object id = p.get(0);
            if (first.startsWith("HTTP/")) {
                if (ownRequests.remove(id)) return;
                log.accept("[debug] browser <- " + first + "  (#" + id + ")");
            } else if (first.contains("/__tmuh/log")) {
                ownRequests.add(id);   // the debug script reporting to us: not interesting
            } else {
                String host = "";
                for (String l : lines) if (l.toLowerCase().startsWith("host:")) host = l.substring(5).trim();
                if (first.isEmpty()) first = "(no HTTP request line: TLS connection or browser-internal)";
                log.accept("[debug] browser -> " + first + (host.isEmpty() ? "" : "  host " + host) + "  (#" + id + ")");
            }
        } catch (RuntimeException e) {
            log.accept("[debug] http " + shorten(msg.payload, 300));
        }
    }

    /** window-manager events: 4 OnWindowUpdated [id, title, …], 5 closed, 6 activated, 7 OnWindowLoaded [id]. */
    private void logWindow(Msg msg) {
        try {
            java.util.List<?> p = (java.util.List<?>) Json.parse(msg.payload);
            switch (msg.command) {
                case 4: log.accept("[debug] page title: " + p.get(1)); break;
                case 5: log.accept("[debug] browser window closed"); break;
                case 7: log.accept("[debug] page finished loading"); break;
                default: break;
            }
        } catch (RuntimeException ignored) { }
    }

    /** console-logger OnConsoleMessage: [windowID, time, description, uri, context, source, severity?]. */
    private void logConsole(String payload) {
        try {
            java.util.List<?> p = (java.util.List<?>) Json.parse(payload);
            String desc = p.size() > 2 ? String.valueOf(p.get(2)) : payload;
            String uri = p.size() > 3 && p.get(3) != null ? String.valueOf(p.get(3)) : "";
            String src = p.size() > 5 && p.get(5) != null ? String.valueOf(p.get(5)) : "";
            log.accept("[debug] console" + (src.isEmpty() ? "" : "/" + src) + ": "
                    + shorten(desc.replaceAll("\\s+", " "), 500) + (uri.isEmpty() ? "" : "  @ " + uri));
        } catch (RuntimeException e) {
            log.accept("[debug] console " + shorten(payload, 500));
        }
    }

    private static String shorten(String s, int n) { return s.length() <= n ? s : s.substring(0, n) + "…"; }

    // ------------------------------------------------------------------ STP framing

    private static final class Msg {
        int type;            // 1 command, 2 response, 3 event, 4 error
        String service = "";
        int command, tag;
        String payload = "";
    }

    private synchronized void send(OutputStream out, String service, int cmd, String json, String name) throws IOException {
        int t = ++tag;
        pendingName.put(t, name);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        varint(body, 1);                                          // message type: command
        field(body, 1, service.getBytes(StandardCharsets.UTF_8));
        fieldInt(body, 2, cmd);
        fieldInt(body, 3, 1);                                     // format: JSON
        fieldInt(body, 5, t);
        field(body, 8, json.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write("STP".getBytes(StandardCharsets.ISO_8859_1));
        f.write(1);
        varint(f, body.size());
        body.writeTo(f);
        out.write(f.toByteArray());
        out.flush();
    }

    private static Msg readStp1(InputStream in) throws IOException {
        byte[] magic = new byte[4];
        if (!readFully(in, magic)) return null;
        if (magic[0] != 'S' || magic[1] != 'T' || magic[2] != 'P') throw new IOException("STP desync");
        long len = readVarint(in);
        byte[] body = new byte[(int) len];
        if (!readFully(in, body)) return null;
        int[] pos = {0};
        Msg m = new Msg();
        m.type = (int) varintAt(body, pos);
        while (pos[0] < body.length) {
            long key = varintAt(body, pos);
            int field = (int) (key >> 3), wt = (int) (key & 7);
            if (wt == 0) {
                long v = varintAt(body, pos);
                if (field == 2) m.command = (int) v;
                else if (field == 5) m.tag = (int) v;
            } else if (wt == 2) {
                int l = (int) varintAt(body, pos);
                String s = new String(body, pos[0], l, StandardCharsets.UTF_8);
                pos[0] += l;
                if (field == 1) m.service = s;
                else if (field == 8) m.payload = s;
            } else break;
        }
        return m;
    }

    private static String readStp0(InputStream in) throws IOException {
        StringBuilder num = new StringBuilder();
        while (true) {
            int hi = in.read(), lo = in.read();
            if (hi < 0 || lo < 0) throw new IOException("closed in STP/0");
            char ch = (char) ((hi << 8) | lo);
            if (ch == ' ') break;
            num.append(ch);
        }
        int n = Integer.parseInt(num.toString().trim());
        byte[] b = new byte[n * 2];
        if (!readFully(in, b)) throw new IOException("closed in STP/0");
        return new String(b, StandardCharsets.UTF_16BE);
    }

    private static void writeStp0(OutputStream out, String msg) throws IOException {
        out.write((msg.length() + " " + msg).getBytes(StandardCharsets.UTF_16BE));
        out.flush();
    }

    private static void varint(ByteArrayOutputStream o, long v) {
        do {
            int b = (int) (v & 0x7f);
            v >>>= 7;
            if (v != 0) b |= 0x80;
            o.write(b);
        } while (v != 0);
    }

    private static void fieldInt(ByteArrayOutputStream o, int n, long v) { varint(o, (long) n << 3); varint(o, v); }

    private static void field(ByteArrayOutputStream o, int n, byte[] v) {
        varint(o, ((long) n << 3) | 2);
        varint(o, v.length);
        o.write(v, 0, v.length);
    }

    private static long readVarint(InputStream in) throws IOException {
        long r = 0;
        int s = 0, b;
        do {
            b = in.read();
            if (b < 0) throw new IOException("closed");
            r |= (long) (b & 0x7f) << s;
            s += 7;
        } while ((b & 0x80) != 0);
        return r;
    }

    private static long varintAt(byte[] d, int[] pos) {
        long r = 0;
        int s = 0, b;
        do {
            b = d[pos[0]++] & 0xff;
            r |= (long) (b & 0x7f) << s;
            s += 7;
        } while ((b & 0x80) != 0);
        return r;
    }

    private static boolean readFully(InputStream in, byte[] b) throws IOException {
        int o = 0;
        while (o < b.length) {
            int n = in.read(b, o, b.length - o);
            if (n < 0) return false;
            o += n;
        }
        return true;
    }
}
