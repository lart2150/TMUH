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
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/**
 * TiVo mind RPC ("MRPC/2") over the plain websocket on port 1502, authenticated with the MAK.
 * Same protocol as the TiVo web/phone apps; one request at a time, one reply each.
 */
final class MindClient implements Closeable {
    static final int PORT = 1502;

    private final Socket sock;
    private final InputStream in;
    private final OutputStream out;
    private final SecureRandom rnd = new SecureRandom();
    private final int sessionId;
    private int rpcId;

    static final int CONNECT_TIMEOUT_MS = 5000;   // LAN: a live Mini answers in milliseconds
    static final int REPLY_TIMEOUT_MS = 10000;    // a just-booted Mini can be slow to answer the MAK login

    MindClient(String host) throws IOException {
        sock = new Socket();
        sock.connect(new InetSocketAddress(host, PORT), CONNECT_TIMEOUT_MS);
        sock.setSoTimeout(REPLY_TIMEOUT_MS);
        in = sock.getInputStream();
        out = sock.getOutputStream();
        sessionId = rnd.nextInt() & 0x7fffffff;
        handshake(host);
    }

    private void handshake(String host) throws IOException {
        byte[] k = new byte[16];
        rnd.nextBytes(k);
        String req = "GET / HTTP/1.1\r\nHost: " + host + ":" + PORT + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(k) + "\r\nSec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Protocol: com.tivo.mindrpc.2\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) throw new IOException("connection closed during websocket handshake");
            hdr.write(b);
            state = (b == (state % 2 == 0 ? '\r' : '\n')) ? state + 1 : (b == '\r' ? 1 : 0);
        }
        String status = hdr.toString("ISO-8859-1").split("\r\n")[0];
        if (!status.contains(" 101 ")) throw new IOException("websocket upgrade refused: " + status);
    }

    /** Authenticates with the Media Access Key. Returns true on success. */
    boolean authenticate(String mak) throws IOException {
        Map<String, Object> r = request("bodyAuthenticate",
                Json.obj("credential", Json.obj("type", "makCredential", "key", mak)));
        return "success".equals(r.get("status"));
    }

    /** Sends one request and waits for its reply. */
    @SuppressWarnings("unchecked")
    synchronized Map<String, Object> request(String type, Map<String, Object> data) throws IOException {
        int id = ++rpcId;
        Object bodyIdObj = data.get("bodyId");
        String bodyId = bodyIdObj == null ? "" : bodyIdObj.toString();
        String eol = "\r\n";
        String headers = "Type: request" + eol + "RpcId: " + id + eol + "SchemaVersion: 17" + eol
                + "Content-Type: application/json" + eol + "RequestType: " + type + eol
                + "ResponseCount: single" + eol + "BodyId: " + bodyId + eol
                + "X-ApplicationName: Quicksilver" + eol + "X-ApplicationVersion: 1.2" + eol
                + "X-ApplicationSessionId: 0x" + Integer.toHexString(sessionId) + eol;
        Map<String, Object> body = new java.util.LinkedHashMap<>(data);
        body.put("type", type);
        String b = Json.write(body);
        int hl = headers.getBytes(StandardCharsets.UTF_8).length + 2;
        int bl = b.getBytes(StandardCharsets.UTF_8).length;
        sendText("MRPC/2 " + hl + " " + bl + eol + headers + eol + b);

        while (true) {
            String msg = readText();
            int sep = msg.indexOf("\r\n\r\n");
            if (sep < 0) continue;
            String head = msg.substring(0, sep);
            // replies carry the RpcId of the request; skip anything else (events, etc.)
            if (!head.matches("(?s).*\\r\\nRpcId: " + id + "\\r\\n.*") && !head.contains("RpcId: " + id + "\r\n")) continue;
            String json = msg.substring(sep + 4);
            Object o = Json.parse(json);
            if (o instanceof Map) return (Map<String, Object>) o;
            throw new IOException("unexpected reply: " + json);
        }
    }

    private void sendText(String s) throws IOException {
        byte[] p = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x81);
        if (p.length < 126) f.write(0x80 | p.length);
        else if (p.length < 65536) { f.write(0x80 | 126); f.write(p.length >> 8); f.write(p.length); }
        else {
            f.write(0x80 | 127);
            long n = p.length;
            for (int sh = 56; sh >= 0; sh -= 8) f.write((int) (n >> sh));
        }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        f.write(mask);
        for (int i = 0; i < p.length; i++) f.write(p[i] ^ mask[i & 3]);
        out.write(f.toByteArray());
        out.flush();
    }

    private String readText() throws IOException {
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        while (true) {
            int b0 = readByte(), b1 = readByte();
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0f;
            long len = b1 & 0x7f;
            if (len == 126) len = (readByte() << 8) | readByte();
            else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | readByte(); }
            byte[] mask = null;
            if ((b1 & 0x80) != 0) { mask = new byte[4]; readFully(mask); }
            byte[] pl = new byte[(int) len];
            readFully(pl);
            if (mask != null) for (int i = 0; i < pl.length; i++) pl[i] ^= mask[i & 3];
            if (op == 0x8) throw new IOException("TiVo closed the connection");
            if (op == 0x9 || op == 0xA) continue;   // ping/pong
            msg.write(pl);
            if (fin) return msg.toString("UTF-8");
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("connection closed");
        return b;
    }

    private void readFully(byte[] b) throws IOException {
        int o = 0;
        while (o < b.length) {
            int n = in.read(b, o, b.length - o);
            if (n < 0) throw new IOException("connection closed");
            o += n;
        }
    }

    @Override
    public void close() {
        try { sock.close(); } catch (IOException ignored) { }
    }
}
