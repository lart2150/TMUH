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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plain-HTTP front for TiVo's TE4 upgrade web app.
 *
 * The TE3 Mini's browser (Opera 12.51, 2012 root store) can't validate www.tivo.com's current certificate chain
 * (Sectigo R46 root), so the real app shows Opera's "Please check your internet connection" blue dog. This server
 * fetches the app over HTTPS with Java's modern trust store and hands it to the Mini over plain HTTP:
 *
 *   /hydra/...                 -> https://www.tivo.com/hydra/...
 *   /tivo-assets/...           -> https://www.tivo.com/tivo-assets/...  (tutorial video)
 *   /__ext/<host>/<path>       -> https://<host>/<path>                 (e.g. jQuery from ajax.googleapis.com)
 *
 * Absolute https URLs inside HTML/JS/CSS/resource files are rewritten to the /__ext/ form so nothing on the
 * page needs TLS.
 */
final class UpgradeProxy {
    static final String ORIGIN_HOST = "www.tivo.com";
    static final String APP_PATH = "/hydra/upgrade/retail/index.html";

    /**
     * The only hosts the proxy fetches from (also checked on every redirect hop), so it can't be used as an open
     * proxy or to serve someone else's content from the app's origin.
     */
    private static final Set<String> ALLOWED_HOSTS = Set.of("www.tivo.com", "tivo.com", "ajax.googleapis.com");

    static boolean allowed(String host) { return host != null && ALLOWED_HOSTS.contains(host.toLowerCase(Locale.ROOT)); }

    // https://host/  or  //host/   (protocol-relative)   -> /__ext/host/
    private static final Pattern ABS_URL = Pattern.compile("(?i)(?:https?:)?//([a-z0-9.-]+\\.[a-z]{2,})(?=[/\"'?])");

    private final Consumer<String> log;
    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)   // followed by hand in send(), host-checked
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    /** host+path (no query) -> body as served to the Mini (text already rewritten). Video is never cached. */
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private static final class Cached {
        final byte[] body;
        final String type;
        Cached(byte[] body, String type) { this.body = body; this.type = type; }
    }
    private HttpServer server;
    private int port;
    private volatile boolean debug;

    /** When on, index.html gets a small script that reports console output, JS errors, keys and the upgrade call. */
    void setDebug(boolean on) { debug = on; }

    UpgradeProxy(Consumer<String> log) {
        this.log = log;
    }

    synchronized void start(int port) throws IOException {
        if (server != null && this.port == port) return;
        stop();
        HttpServer s = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 32);
        s.createContext("/", this::handle);
        s.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "proxy");
            t.setDaemon(true);
            return t;
        }));
        s.start();
        server = s;
        this.port = port;
        log.accept("Proxy listening on port " + port + " (all interfaces) -> https://" + ORIGIN_HOST);
    }

    synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
            log.accept("Proxy stopped.");
        }
    }

    synchronized boolean isRunning() { return server != null; }

    private volatile String prefetchResult;   // null = not done yet; "" = ok; else error text

    /**
     * Downloads the whole app into memory before the Mini asks for it: index.html, then everything it references
     * (scripts, CSS and their url()s, the .res resource files and the images they list). Returns null when the app
     * itself is reachable (missing optional files are only logged), else an error message.
     */
    private final Object prefetchLock = new Object();

    String prefetch() {
        synchronized (prefetchLock) {
            return prefetchLocked();
        }
    }

    private String prefetchLocked() {
        if (prefetchResult != null && prefetchResult.isEmpty()) return null;
        long t0 = System.currentTimeMillis();
        String base = APP_PATH.substring(0, APP_PATH.lastIndexOf('/') + 1);
        java.util.Deque<String> queue = new java.util.ArrayDeque<>(List.of(APP_PATH,
                base + "res/upgrade/common/resources.res", base + "res/upgrade/mini/resources.res",
                // the page asks for common and mini together and the last one to arrive wins: serve both from memory
                base + "res/downgrade/common/resources.res", base + "res/downgrade/mini/resources.res", "/favicon.ico"));
        Set<String> seen = new java.util.HashSet<>(queue);
        int ok = 0, failed = 0;
        long bytes = 0;
        while (!queue.isEmpty()) {
            String path = queue.poll();
            Cached c;
            try {
                c = fetch(path, null);
            } catch (Exception e) {
                c = null;
                if (path.equals(APP_PATH)) return prefetchResult = "cannot reach https://" + ORIGIN_HOST + " (" + e + ")";
            }
            if (c == null) {
                if (path.equals(APP_PATH)) return prefetchResult = "TiVo's upgrade app is not available right now";
                if (!path.equals("/favicon.ico")) { failed++; log.accept("Prefetch: missing " + path); }
                continue;
            }
            ok++;
            bytes += c.body.length;
            for (String ref : references(path, c.body)) {
                if (seen.add(ref)) queue.add(ref);
            }
        }
        log.accept(String.format("Prefetched %d files (%d KB) from %s in %.1f s%s", ok, bytes / 1024, ORIGIN_HOST,
                (System.currentTimeMillis() - t0) / 1000.0, failed > 0 ? ", " + failed + " missing" : ""));
        prefetchResult = "";
        return null;
    }

    private static final Pattern HTML_REF = Pattern.compile("(?i)(?:src|href)\\s*=\\s*\"([^\"#]+)\"");
    private static final Pattern CSS_REF = Pattern.compile("(?i)url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)");
    private static final Pattern RES_REF = Pattern.compile("(?i)([A-Za-z0-9_./-]+\\.(?:png|jpe?g|gif|css|ttf))");

    /** Same-server paths referenced by an HTML, CSS or .res file, resolved against that file's location. */
    private static List<String> references(String path, byte[] body) {
        String e = ext(path);
        Pattern p = e.equals("html") ? HTML_REF : e.equals("css") ? CSS_REF : e.equals("res") ? RES_REF : null;
        List<String> out = new java.util.ArrayList<>();
        if (p == null) return out;
        Matcher m = p.matcher(new String(body, StandardCharsets.UTF_8));
        URI here = URI.create("http://proxy" + path);
        while (m.find()) {
            String ref = m.group(1).trim();
            if (ref.isEmpty() || ref.contains("://") || ref.startsWith("data:") || ref.startsWith("x-tivo")
                    || ref.endsWith(".mp4")) continue;
            try {
                String resolved = here.resolve(ref).getRawPath();
                if (resolved != null && !resolved.contains("..")) out.add(resolved);
            } catch (IllegalArgumentException ignored) { }
        }
        return out;
    }

    /**
     * host+path+query a proxy request is cached under. The app page's query (reason=, hostName=, …) is only read
     * by its own JavaScript, so it's dropped there; everywhere else the query is part of the key.
     */
    private static String cacheKey(String rawPath, String query) {
        String[] hp = upstreamOf(rawPath);
        boolean keepQuery = query != null && !query.isEmpty() && !rawPath.equals(APP_PATH);
        return hp[0] + hp[1] + (keepQuery ? "?" + query : "");
    }

    /** Fetches a proxy path into the cache (or returns the cached copy). Null if upstream doesn't have it. */
    private Cached fetch(String rawPath, String query) throws Exception {
        String key = cacheKey(rawPath, query);
        Cached c = cache.get(key);
        if (c != null) return c;
        HttpResponse<byte[]> r = send(URI.create("https://" + key), null, Duration.ofSeconds(30),
                HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() != 200) return null;
        byte[] body = r.body();
        if (looksLikeText(rawPath)) body = rewrite(new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
        c = new Cached(body, contentType(rawPath, r.headers().firstValue("Content-Type").orElse(null)));
        cache.put(key, c);
        return c;
    }

    /** GET with redirects followed by hand: every hop must be https to an allowed host. */
    private <T> HttpResponse<T> send(URI uri, String range, Duration timeout, HttpResponse.BodyHandler<T> handler)
            throws Exception {
        for (int hop = 0; hop < 5; hop++) {
            if (!"https".equalsIgnoreCase(uri.getScheme()) || !allowed(uri.getHost()))
                throw new IOException("refusing to fetch " + uri.getScheme() + "://" + uri.getHost());
            HttpRequest.Builder rb = HttpRequest.newBuilder(uri).timeout(timeout)
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", "Mozilla/5.0 (TMUH TiVo Mini upgrade proxy)");
            if (range != null) rb.header("Range", range);
            HttpResponse<T> r = client.send(rb.GET().build(), handler);
            int st = r.statusCode();
            String loc = r.headers().firstValue("Location").orElse(null);
            if (st < 300 || st > 399 || st == 304 || loc == null) return r;
            if (r.body() instanceof InputStream) ((InputStream) r.body()).close();
            uri = uri.resolve(loc);
        }
        throw new IOException("too many redirects");
    }

    /** {host, path} that a proxy path stands for. */
    private static String[] upstreamOf(String rawPath) {
        if (rawPath.startsWith("/__ext/")) {
            int slash = rawPath.indexOf('/', 7);
            return new String[]{slash < 0 ? rawPath.substring(7) : rawPath.substring(7, slash),
                    slash < 0 ? "/" : rawPath.substring(slash)};
        }
        return new String[]{ORIGIN_HOST, rawPath};
    }

    private void handle(HttpExchange ex) throws IOException {
        String who = ex.getRemoteAddress().getAddress().getHostAddress();
        String rawPath = ex.getRequestURI().getRawPath();
        String query = ex.getRequestURI().getRawQuery();
        try {
            if (!"GET".equals(ex.getRequestMethod()) && !"HEAD".equals(ex.getRequestMethod())
                    && !rawPath.equals("/__tmuh/log")) {
                send(ex, 405, "text/plain", "method not allowed".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (rawPath.equals("/__tmuh/log")) {
                String msg = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                log.accept("[page] " + msg.replaceAll("[\\r\\n]+", " ").trim());
                send(ex, 204, "text/plain", new byte[0]);
                return;
            }
            if (rawPath.equals("/__tmuh/debug.js")) {
                send(ex, 200, "application/javascript; charset=utf-8", DEBUG_JS.getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (rawPath.equals("/") || rawPath.isEmpty()) {
                String html = "<html><body><h3>TiVo Mini upgrade proxy</h3><p><a href=\"" + APP_PATH
                        + "?reason=auto&amp;clientUiType=encore&amp;hostUiType=hydra\">upgrade app</a></p></body></html>";
                send(ex, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
                return;
            }
            String[] hp = upstreamOf(rawPath);
            String host = hp[0], path = hp[1];
            if (!allowed(host) || path.contains("..")) {
                log.accept(who + " refused " + rawPath);
                send(ex, 403, "text/plain", "host not allowed".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String upstream = "https://" + host + path + (query != null ? "?" + query : "");
            forward(ex, who, upstream, rawPath, query);
        } catch (Exception e) {
            log.accept(who + " " + rawPath + " -> ERROR " + e);
            try {
                send(ex, 502, "text/plain", ("upstream error: " + e).getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) { }
        } finally {
            ex.close();
        }
    }

    private void forward(HttpExchange ex, String who, String upstream, String rawPath, String query) throws Exception {
        String range = ex.getRequestHeaders().getFirst("Range");

        if (range == null && !ext(rawPath).equals("mp4")) {
            boolean wasCached = cache.containsKey(cacheKey(rawPath, query));
            Cached c = fetch(rawPath, query);
            if (c != null) {
                log.accept(who + " GET " + rawPath + (wasCached ? " (prefetched)" : " -> 200"));
                send(ex, 200, c.type, inject(rawPath, c.body));
                return;
            }
            // not 200 upstream: fall through and pass the real status along
        }

        HttpResponse<InputStream> r = send(URI.create(upstream), range, Duration.ofSeconds(60),
                HttpResponse.BodyHandlers.ofInputStream());
        int status = r.statusCode();
        String upstreamType = r.headers().firstValue("Content-Type").orElse(null);
        String ct = contentType(rawPath, upstreamType);
        log.accept(who + " GET " + rawPath + " -> " + status);

        // video / range requests / errors: stream through, keep range headers for the video player
        for (String h : List.of("Content-Range", "Accept-Ranges", "Last-Modified", "ETag", "Cache-Control")) {
            r.headers().firstValue(h).ifPresent(v -> ex.getResponseHeaders().set(h, v));
        }
        ex.getResponseHeaders().set("Content-Type", ct);
        long len = r.headers().firstValueAsLong("Content-Length").orElse(-1);
        boolean head = "HEAD".equals(ex.getRequestMethod());
        ex.sendResponseHeaders(status, head ? -1 : (len >= 0 ? (len == 0 ? -1 : len) : 0));
        try (InputStream in = r.body(); OutputStream out = ex.getResponseBody()) {
            if (!head) in.transferTo(out);
        }
    }

    /** Adds the debug script as the first thing in <head> of the app page when debug is on. */
    private byte[] inject(String rawPath, byte[] body) {
        if (!debug || !rawPath.endsWith(".html")) return body;
        String html = new String(body, StandardCharsets.UTF_8);
        int i = html.toLowerCase(Locale.ROOT).indexOf("<head>");
        if (i < 0) return body;
        html = html.substring(0, i + 6) + "\n<script src=\"/__tmuh/debug.js\"></script>" + html.substring(i + 6);
        return html.getBytes(StandardCharsets.UTF_8);
    }

    /** ES5 only (Opera 12 Presto). Reports back to /__tmuh/log with async XHR posts. */
    private static final String DEBUG_JS = String.join("\n",
        "(function () {",
        "  function send(level, msg) {",
        "    try { var x = new XMLHttpRequest(); x.open('POST', '/__tmuh/log', true);",
        "      x.setRequestHeader('Content-Type', 'text/plain'); x.send(level + ': ' + msg); } catch (e) { }",
        "  }",
        "  function fmt(a) { var o = []; for (var i = 0; i < a.length; i++) { var v = a[i];",
        "    try { o.push(typeof v === 'string' ? v : JSON.stringify(v)); } catch (e) { o.push(String(v)); } } return o.join(' '); }",
        "  var c = window.console || (window.console = {});",
        "  var levels = ['log', 'info', 'warn', 'error', 'debug'];",
        "  for (var i = 0; i < levels.length; i++) (function (l) { var orig = c[l];",
        "    c[l] = function () { send(l, fmt(arguments)); if (orig) { try { orig.apply(c, arguments); } catch (e) { } } }; })(levels[i]);",
        "  window.onerror = function (m, u, line) { send('JS error', m + ' @ ' + u + ':' + line); };",
        "  var keyNames = { 13: 'Enter/Select', 37: 'Left', 38: 'Up', 39: 'Right', 40: 'Down', 8: 'Back', 27: 'Back' };",
        "  document.addEventListener('keydown', function (e) { send('key', (keyNames[e.keyCode] || '') + ' (' + e.keyCode + ')'); }, true);",
        "  send('info', 'page loaded: ' + location.href);",
        "  send('info', 'browser: ' + navigator.userAgent);",
        "  // wrap the TiVo client so the upgrade call and its result are logged",
        "  function hook() {",
        "    if (!window.tivo || !tivo.client || !tivo.client.createClient || tivo.client.__tmuh) return;",
        "    tivo.client.__tmuh = true;",
        "    var create = tivo.client.createClient;",
        "    tivo.client.createClient = function (cbs) {",
        "      var ready = cbs && cbs.ready, err = cbs && cbs.error, mine = {};",
        "      if (cbs) for (var k in cbs) mine[k] = cbs[k];   // keep any other callbacks the app passes",
        "      mine.ready = function (client) {",
        "          try { var gd = client.getDevice; client.getDevice = function () { var d = gd.apply(client, arguments);",
        "            if (d && d.softwareMapChangeRequest && !d.__tmuh) { d.__tmuh = true; var smc = d.softwareMapChangeRequest;",
        "              d.softwareMapChangeRequest = function (isUpgrade, cb) { send('upgrade', 'softwareMapChangeRequest(' + isUpgrade + ') called');",
        "                return smc.call(d, isUpgrade, function (e) { send('upgrade', 'softwareMapChangeRequest result: ' + (e ? 'ERROR ' + fmt([e]) : 'success'));",
        "                  if (cb) return cb.apply(this, arguments); }); }; }",
        "            return d; }; } catch (e) { send('error', 'hook getDevice: ' + e); }",
        "          if (ready) return ready.apply(this, arguments); };",
        "      mine.error = function (m) { send('error', 'createClient error: ' + m); if (err) return err.apply(this, arguments); };",
        "      return create.call(tivo.client, mine);",
        "    };",
        "    send('info', 'TiVo client API found');",
        "  }",
        "  try { hook(); } catch (e) { send('error', 'hook: ' + e); }",
        "  window.addEventListener('load', function () { try { hook();",
        "    var smc = (typeof TiVoDevice !== 'undefined') ? typeof new TiVoDevice().softwareMapChangeRequest : 'no TiVoDevice';",
        "    send('info', 'softwareMapChangeRequest available: ' + smc); } catch (e) { send('error', 'probe: ' + e); } }, false);",
        "})();");

    static String rewrite(String body) {
        Matcher m = ABS_URL.matcher(body);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String host = m.group(1);
            String repl;
            if (host.equalsIgnoreCase(ORIGIN_HOST)) repl = "";              // same origin -> root-relative
            else if (allowed(host)) repl = "/__ext/" + host;
            else repl = m.group(0);                                           // leave foreign links alone
            m.appendReplacement(out, Matcher.quoteReplacement(repl));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static final Set<String> TEXT_EXT = Set.of("html", "htm", "js", "css", "res", "json", "txt");

    private static boolean looksLikeText(String path) {
        return TEXT_EXT.contains(ext(path));
    }

    private static String ext(String path) {
        int dot = path.lastIndexOf('.'), slash = path.lastIndexOf('/');
        return dot > slash ? path.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    /** Opera on the Mini needs correct MIME types (text/css, application/javascript) or it ignores the file. */
    private static String contentType(String path, String upstream) {
        switch (ext(path)) {
            case "html": case "htm": return "text/html; charset=utf-8";
            case "js": return "application/javascript; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "res": case "txt": return "text/plain; charset=utf-8";
            case "json": return "application/json; charset=utf-8";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "ttf": return "font/ttf";
            case "mp4": return "video/mp4";
            default: return upstream != null ? upstream : "application/octet-stream";
        }
    }

    private static void send(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        boolean head = "HEAD".equals(ex.getRequestMethod());
        ex.sendResponseHeaders(status, head ? -1 : (body.length == 0 ? -1 : body.length));
        if (!head && body.length > 0) {
            try (OutputStream o = ex.getResponseBody()) {
                o.write(body);
            }
        }
    }
}
