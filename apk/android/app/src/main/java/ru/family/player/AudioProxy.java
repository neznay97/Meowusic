package ru.family.player;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Крошечный посредник на 127.0.0.1 для эквалайзера.
 * Сайты музыки не разрешают странице «трогать» звук (нет CORS), и Web Audio
 * тогда выдаёт тишину. Посредник отдаёт тот же поток, добавив Access-Control-Allow-Origin.
 * Слушает только этот телефон, а путь защищён случайным ключом.
 */
final class AudioProxy {
    private static AudioProxy instance;
    private final ServerSocket server;
    private final String key;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    /**
     * Путь посредника на адресе самого приложения (https://localhost/_px/…).
     * Раньше был http://127.0.0.1:порт, но WebView не пускает http-звук в https-страницу
     * (mixed content) — с эквалайзером музыка переставала играть совсем.
     */
    static final String PATH = "/_px/";

    static String base() {
        return PATH + sameOriginKey() + "/";
    }

    private static String soKey;
    private static synchronized String sameOriginKey() {
        if (soKey == null) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            soKey = sb.toString();
        }
        return soKey;
    }

    /** Из WebViewClient.shouldInterceptRequest: свой запрос посредника → поток трека; иначе null. */
    static android.webkit.WebResourceResponse intercept(android.webkit.WebResourceRequest req) {
        android.net.Uri u = req.getUrl();
        String path = u.getPath();
        if (path == null || !path.startsWith(PATH) || !"localhost".equals(u.getHost())) return null;
        String raw = u.getEncodedPath();
        String prefix = PATH + sameOriginKey() + "/";
        java.util.Map<String, String> hdr = new java.util.HashMap<>();
        hdr.put("Cache-Control", "no-store");
        try {
            if (raw == null || !raw.startsWith(prefix)) throw new SecurityException();
            String target = URLDecoder.decode(raw.substring(prefix.length()), "UTF-8");
            if (!target.startsWith("https://") && !target.startsWith("http://")) throw new SecurityException();
            String range = null;
            for (java.util.Map.Entry<String, String> e : req.getRequestHeaders().entrySet())
                if ("range".equalsIgnoreCase(e.getKey())) range = e.getValue();

            final HttpURLConnection c = (HttpURLConnection) new URL(target).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36");
            if (range != null) c.setRequestProperty("Range", range);
            int code = c.getResponseCode();
            String ct = c.getContentType();
            String mime = ct != null ? ct.split(";")[0].trim() : "audio/mpeg";
            long len = c.getContentLengthLong();
            if (len >= 0) hdr.put("Content-Length", String.valueOf(len));
            String cr = c.getHeaderField("Content-Range");
            if (cr != null) hdr.put("Content-Range", cr);
            hdr.put("Accept-Ranges", "bytes");
            hdr.put("Access-Control-Allow-Origin", "*");
            InputStream body = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (body == null) body = new java.io.ByteArrayInputStream(new byte[0]);
            final InputStream src = body;
            InputStream wrapped = new java.io.FilterInputStream(src) {
                @Override public void close() throws java.io.IOException {
                    try { super.close(); } finally { c.disconnect(); }
                }
            };
            String reason = code == 206 ? "Partial Content" : code == 200 ? "OK" : "Upstream";
            if (code >= 300 && code < 400) code = 502;   // редиректы WebResourceResponse не принимает
            return new android.webkit.WebResourceResponse(mime, null, code, reason, hdr, wrapped);
        } catch (SecurityException e) {
            return new android.webkit.WebResourceResponse("text/plain", null, 403, "Forbidden", hdr, new java.io.ByteArrayInputStream(new byte[0]));
        } catch (Exception e) {
            return new android.webkit.WebResourceResponse("text/plain", null, 502, "Bad Gateway", hdr, new java.io.ByteArrayInputStream(new byte[0]));
        }
    }

    /** Старый посредник на 127.0.0.1 (не используется страницей; оставлен для отладки). */
    static synchronized String localBase() throws Exception {
        if (instance == null) instance = new AudioProxy();
        return "http://127.0.0.1:" + instance.server.getLocalPort() + "/" + instance.key + "/";
    }

    private AudioProxy() throws Exception {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        key = sb.toString();
        server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(this::loop, "AudioProxy");
        t.setDaemon(true);
        t.start();
    }

    private void loop() {
        while (true) {
            try {
                Socket s = server.accept();
                pool.execute(() -> serve(s));
            } catch (Exception e) {
                if (server.isClosed()) return;
            }
        }
    }

    private void serve(Socket s) {
        HttpURLConnection c = null;
        try (Socket sock = s) {
            sock.setSoTimeout(30000);
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.ISO_8859_1));
            String line = in.readLine();
            if (line == null) return;
            String[] parts = line.split(" ");
            String range = null;
            for (String h; (h = in.readLine()) != null && !h.isEmpty(); ) {
                if (h.toLowerCase().startsWith("range:")) range = h.substring(6).trim();
            }
            OutputStream out = sock.getOutputStream();
            if (parts.length < 2) return;
            if ("OPTIONS".equals(parts[0])) {
                write(out, "HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: *\r\n"
                    + "Access-Control-Allow-Headers: *\r\nAccess-Control-Allow-Methods: GET\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            String prefix = "/" + key + "/";
            if (!parts[1].startsWith(prefix)) { write(out, "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"); return; }
            String target = URLDecoder.decode(parts[1].substring(prefix.length()), "UTF-8");
            if (!target.startsWith("https://") && !target.startsWith("http://")) {
                write(out, "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }

            c = (HttpURLConnection) new URL(target).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36");
            if (range != null) c.setRequestProperty("Range", range);
            int code = c.getResponseCode();

            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content" : code == 200 ? " OK" : " Upstream").append("\r\n");
            String ct = c.getContentType();
            h.append("Content-Type: ").append(ct != null ? ct : "audio/mpeg").append("\r\n");
            long len = c.getContentLengthLong();
            if (len >= 0) h.append("Content-Length: ").append(len).append("\r\n");
            String cr = c.getHeaderField("Content-Range");
            if (cr != null) h.append("Content-Range: ").append(cr).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            h.append("Access-Control-Allow-Origin: *\r\n");
            h.append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n");
            h.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n");
            write(out, h.toString());

            InputStream body = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (body != null) {
                byte[] buf = new byte[32 * 1024];
                for (int n; (n = body.read(buf)) > 0; ) out.write(buf, 0, n);
                body.close();
            }
            out.flush();
        } catch (Exception ignored) {
            // плеер закрыл соединение (перемотка, следующий трек) — это нормально
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void write(OutputStream out, String s) throws Exception {
        out.write(s.getBytes(StandardCharsets.ISO_8859_1));
    }
}
