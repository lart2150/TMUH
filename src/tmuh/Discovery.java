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
import java.io.Closeable;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Finds TiVo boxes on the LAN two ways:
 *  - mDNS (Bonjour): _tivo-device._tcp / _tivo-mindrpc._tcp, TXT has TSN, swversion, platform (TE4 boxes answer).
 *  - TiVoConnect UDP beacons on port 2190: "identity=TSN swversion=… machine=name" (TE3 Minis broadcast these ~every minute).
 */
final class Discovery implements Closeable {

    static final class Device {
        String tsn = "";        // e.g. A93000190XXXXXX
        String name = "";
        String ip = "";
        String swVersion = "";
        String platform = "";
        String source = "";

        boolean isMini() { return isMiniTsn(tsn); }

        String uiGeneration() { return generation(swVersion); }

        @Override
        public String toString() {
            StringBuilder b = new StringBuilder();
            b.append(name.isEmpty() ? "(unnamed)" : name).append("  ").append(ip);
            if (!tsn.isEmpty()) b.append("  TSN ").append(tsn);
            if (!swVersion.isEmpty()) b.append("  ").append(swVersion).append(" [").append(uiGeneration()).append(']');
            if (!isMini() && !tsn.isEmpty()) b.append("  (not a Mini)");
            return b.toString();
        }
    }

    /** Mini TSNs start with A90 (Mini), A92 (Mini, 2nd rev) or A93 (Mini VOX). */
    static boolean isMiniTsn(String tsn) {
        String t = tsn.replace("-", "").replace("tsn:", "").toUpperCase();
        return t.startsWith("A90") || t.startsWith("A92") || t.startsWith("A93");
    }

    /** 20.x = TE3 (encore); 21.x and later = TE4 (hydra). */
    static String generation(String sw) {
        if (sw == null || sw.isEmpty()) return "?";
        try {
            int major = Integer.parseInt(sw.split("\\.")[0]);
            return major >= 21 ? "TE4" : "TE3";
        } catch (NumberFormatException e) {
            return "?";
        }
    }

    private final Map<String, Device> byKey = new HashMap<>();
    private final Consumer<Device> onUpdate;
    private final Consumer<String> log;
    private final List<DatagramSocket> sockets = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean running = true;

    Discovery(Consumer<Device> onUpdate, Consumer<String> log) {
        this.onUpdate = onUpdate;
        this.log = log;
    }

    void start() {
        Thread b = new Thread(this::beaconLoop, "beacon-listener");
        b.setDaemon(true);
        b.start();
        Thread m = new Thread(this::mdnsLoop, "mdns");
        m.setDaemon(true);
        m.start();
    }

    /** Re-sends the mDNS queries (Refresh button). */
    void refresh() {
        Thread m = new Thread(this::mdnsQueryOnce, "mdns-refresh");
        m.setDaemon(true);
        m.start();
    }

    // ---------------------------------------------------------------- beacons (UDP 2190)

    private void beaconLoop() {
        DatagramSocket s;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(2190));
            sockets.add(s);
        } catch (Exception e) {
            log.accept("Beacon listener on UDP 2190 unavailable (" + e.getMessage() + "); mDNS only."
                    + " Close other TiVo tools (kmttg, pyTivo) to also hear TE3 beacons.");
            return;
        }
        byte[] buf = new byte[4096];
        while (running) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                String txt = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                if (!txt.startsWith("tivoconnect=")) continue;
                Map<String, String> kv = new HashMap<>();
                for (String line : txt.split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq > 0) kv.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
                String tsn = kv.getOrDefault("identity", "");
                if (!tsn.replace("tsn:", "").replace("-", "").matches("[0-9A-Fa-f]{15}")) continue;   // not a TiVo
                merge(tsn, p.getAddress().getHostAddress(), kv.get("machine"), kv.get("swversion"),
                        kv.get("platform"), "beacon");
            } catch (Exception e) {
                if (running) log.accept("beacon: " + e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- mDNS

    private static final String[] SERVICES = {"_tivo-mindrpc._tcp.local", "_tivo-device._tcp.local"};

    private void mdnsLoop() {
        // a few rounds early on, then every 30 s while the app is open
        long[] delays = {0, 1500, 4000, 10000};
        try {
            for (long d : delays) {
                Thread.sleep(d);
                if (!running) return;
                mdnsQueryOnce();
            }
            while (running) {
                Thread.sleep(30000);
                if (running) mdnsQueryOnce();
            }
        } catch (InterruptedException ignored) { }
    }

    private void mdnsQueryOnce() {
        for (InetAddress local : localIPv4()) {
            Thread t = new Thread(() -> mdnsOnInterface(local), "mdns-" + local.getHostAddress());
            t.setDaemon(true);
            t.start();
        }
    }

    private void mdnsOnInterface(InetAddress local) {
        try (DatagramSocket s = new DatagramSocket(new InetSocketAddress(local, 0))) {
            sockets.add(s);
            s.setSoTimeout(500);
            InetSocketAddress group = new InetSocketAddress("224.0.0.251", 5353);
            for (String svc : SERVICES) {
                byte[] q = query(svc);
                s.send(new DatagramPacket(q, q.length, group));
            }
            long end = System.currentTimeMillis() + 3000;
            byte[] buf = new byte[9000];
            while (running && System.currentTimeMillis() < end) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                try {
                    parseResponse(java.util.Arrays.copyOf(p.getData(), p.getLength()), p.getAddress());
                } catch (RuntimeException e) {
                    // malformed or unrelated packet
                }
            }
            sockets.remove(s);
        } catch (Exception e) {
            // interface without multicast etc. — ignore
        }
    }

    private static byte[] query(String name) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int[] hdr = {0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0};   // id 0, flags 0, qdcount 1
        for (int b : hdr) o.write(b);
        writeName(o, name);
        o.write(0); o.write(12);           // PTR
        o.write(0x80); o.write(1);         // QU (unicast response please) | IN
        return o.toByteArray();
    }

    private static void writeName(ByteArrayOutputStream o, String name) {
        for (String label : name.split("\\.")) {
            byte[] l = label.getBytes(StandardCharsets.UTF_8);
            o.write(l.length);
            o.write(l, 0, l.length);
        }
        o.write(0);
    }

    private void parseResponse(byte[] d, InetAddress from) {
        int qd = u16(d, 4), an = u16(d, 6), ns = u16(d, 8), ar = u16(d, 10);
        int[] pos = {12};
        for (int i = 0; i < qd; i++) { readName(d, pos); pos[0] += 4; }
        Map<String, String> txt = new HashMap<>();   // instance -> TXT
        Map<String, String> srvHost = new HashMap<>(); // instance -> target host
        Map<String, String> aRec = new HashMap<>();    // host -> ip
        for (int i = 0; i < an + ns + ar; i++) {
            String name = readName(d, pos);
            int type = u16(d, pos[0]);
            int rdlen = u16(d, pos[0] + 8);
            int rd = pos[0] + 10;
            pos[0] = rd + rdlen;
            if (type == 16) {          // TXT
                StringBuilder b = new StringBuilder();
                int p = rd;
                while (p < rd + rdlen) {
                    int l = d[p] & 0xff;
                    b.append(new String(d, p + 1, l, StandardCharsets.UTF_8)).append('\n');
                    p += 1 + l;
                }
                txt.put(name, b.toString());
            } else if (type == 33) {   // SRV
                int[] p = {rd + 6};
                srvHost.put(name, readName(d, p));
            } else if (type == 1 && rdlen == 4) {
                aRec.put(name, (d[rd] & 0xff) + "." + (d[rd + 1] & 0xff) + "." + (d[rd + 2] & 0xff) + "." + (d[rd + 3] & 0xff));
            }
        }
        for (Map.Entry<String, String> e : txt.entrySet()) {
            Map<String, String> kv = new HashMap<>();
            for (String line : e.getValue().split("\n")) {
                int eq = line.indexOf('=');
                if (eq > 0) kv.put(line.substring(0, eq), line.substring(eq + 1));
            }
            String tsn = kv.get("TSN");
            if (tsn == null) continue;
            String instance = e.getKey();
            String friendly = instance.contains(".") ? instance.substring(0, instance.indexOf('.')) : instance;
            String host = srvHost.get(instance);
            String ip = host != null && aRec.containsKey(host) ? aRec.get(host) : from.getHostAddress();
            merge(tsn, ip, friendly, kv.get("swversion"), kv.get("platform"), "mDNS");
        }
    }

    private static int u16(byte[] d, int p) { return ((d[p] & 0xff) << 8) | (d[p + 1] & 0xff); }

    private static String readName(byte[] d, int[] pos) {
        StringBuilder b = new StringBuilder();
        int p = pos[0];
        boolean jumped = false;
        int guard = 0;
        while (guard++ < 128) {
            int l = d[p] & 0xff;
            if (l == 0) { p++; break; }
            if ((l & 0xc0) == 0xc0) {
                int ptr = ((l & 0x3f) << 8) | (d[p + 1] & 0xff);
                if (!jumped) pos[0] = p + 2;
                jumped = true;
                p = ptr;
                continue;
            }
            if (b.length() > 0) b.append('.');
            b.append(new String(d, p + 1, l, StandardCharsets.UTF_8));
            p += 1 + l;
        }
        if (!jumped) pos[0] = p;
        return b.toString();
    }

    // ---------------------------------------------------------------- common

    private void merge(String tsn, String ip, String name, String sw, String platform, String source) {
        tsn = tsn.replace("tsn:", "").replace("-", "").toUpperCase();
        Device dev;
        synchronized (byKey) {
            dev = byKey.computeIfAbsent(tsn, k -> new Device());
            boolean changed = !ip.equals(dev.ip) || (sw != null && !sw.equals(dev.swVersion))
                    || (name != null && !name.equals(dev.name));
            dev.tsn = tsn;
            dev.ip = ip;
            if (name != null && !name.isEmpty()) dev.name = name;
            if (sw != null && !sw.isEmpty()) dev.swVersion = sw;
            if (platform != null) dev.platform = platform;
            if (!dev.source.contains(source)) dev.source = dev.source.isEmpty() ? source : dev.source + "+" + source;
            if (!changed) return;
        }
        onUpdate.accept(dev);
    }

    static List<InetAddress> localIPv4() {
        List<InetAddress> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address) out.add(ia.getAddress());
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** The local address the OS would use to reach host (the one the Mini can call back). */
    static String localAddressFor(String host) {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(InetAddress.getByName(host), 9);
            String a = s.getLocalAddress().getHostAddress();
            if (!a.equals("0.0.0.0")) return a;
        } catch (Exception ignored) { }
        List<InetAddress> l = localIPv4();
        return l.isEmpty() ? "127.0.0.1" : l.get(0).getHostAddress();
    }

    @Override
    public void close() {
        running = false;
        synchronized (sockets) {
            for (DatagramSocket s : sockets) s.close();
        }
    }
}
