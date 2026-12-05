package com.mqltv;

import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Lightweight localhost HTTP proxy (127.0.0.1) backed by {@link NetworkClient#getStreamClient()}
 * (OkHttp + Conscrypt TLS 1.2/1.3).
 *
 * Allows legacy hardware MediaPlayer implementations (such as HiSilicon HiMediaPlayer on
 * Huawei EC6108V8 Android 4.2.2, whose native libtlsadp.so is stuck on TLS 1.0 and flaky over WiFi)
 * to play HTTPS and WiFi live MPEG-TS / HLS (.m3u8) streams with full hardware acceleration
 * and zero ExoPlayer frame drops.
 */
public final class LocalStreamProxy {

    private static final String TAG = "LocalStreamProxy";
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final Pattern HLS_URI_ATTR_PATTERN = Pattern.compile("URI=\"([^\"]+)\"");
    private static final int MAX_SESSIONS = 12;

    private static volatile LocalStreamProxy INSTANCE;

    private final ServerSocket serverSocket;
    private final int port;
    private final ExecutorService workerPool;
    private final OkHttpClient httpClient;
    private final AtomicLong sessionCounter = new AtomicLong(1);
    private final Map<Long, Map<String, String>> sessionHeaders = Collections.synchronizedMap(
            new LinkedHashMap<Long, Map<String, String>>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, Map<String, String>> eldest) {
                    return size() > MAX_SESSIONS;
                }
            });

    private LocalStreamProxy() throws IOException {
        this.serverSocket = new ServerSocket(0, 24, InetAddress.getByName("127.0.0.1"));
        this.port = serverSocket.getLocalPort();
        this.workerPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "LocalStreamProxyWorker");
            t.setDaemon(true);
            return t;
        });
        this.httpClient = NetworkClient.getStreamClient().newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .build();

        Thread acceptThread = new Thread(this::acceptLoop, "LocalStreamProxyAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "Started on 127.0.0.1:" + port);
    }

    @Nullable
    public static LocalStreamProxy getInstance() {
        if (INSTANCE == null) {
            synchronized (LocalStreamProxy.class) {
                if (INSTANCE == null) {
                    try {
                        INSTANCE = new LocalStreamProxy();
                    } catch (IOException e) {
                        Log.e(TAG, "Failed to start LocalStreamProxy", e);
                    }
                }
            }
        }
        return INSTANCE;
    }

    /**
     * Wraps an upstream HTTP/HTTPS stream URL into a local {@code http://127.0.0.1:<port>/...} URL.
     */
    @NonNull
    public String wrapUrl(@NonNull String upstreamUrl, @Nullable Map<String, String> headers) {
        long sid = sessionCounter.getAndIncrement();
        Map<String, String> copy = new HashMap<>();
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (!TextUtils.isEmpty(e.getKey()) && !TextUtils.isEmpty(e.getValue())) {
                    copy.put(e.getKey().trim(), e.getValue().trim());
                }
            }
        }
        sessionHeaders.put(sid, copy);
        return buildProxyUrl(sid, upstreamUrl);
    }

    @NonNull
    private String buildProxyUrl(long sessionId, @NonNull String targetUrl) {
        String encoded = Base64.encodeToString(
                targetUrl.getBytes(UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        String extHint = guessPathSegment(targetUrl);
        return "http://127.0.0.1:" + port + "/s/" + sessionId + "/" + extHint + "?u=" + encoded;
    }

    @NonNull
    private static String guessPathSegment(@NonNull String url) {
        String clean = url;
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        int h = clean.indexOf('#');
        if (h >= 0) clean = clean.substring(0, h);
        String lower = clean.toLowerCase(Locale.US);
        if (lower.endsWith(".m3u8")) return "index.m3u8";
        if (lower.endsWith(".ts")) return "seg.ts";
        if (lower.endsWith(".aac")) return "seg.aac";
        if (lower.endsWith(".mp4") || lower.endsWith(".m4s")) return "seg.mp4";
        return "live.ts";
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            try {
                final Socket client = serverSocket.accept();
                workerPool.execute(() -> handleClient(client));
            } catch (Throwable t) {
                if (!serverSocket.isClosed()) {
                    Log.w(TAG, "Accept error: " + t.getMessage());
                }
            }
        }
    }

    private void handleClient(@NonNull Socket client) {
        Response upstreamResp = null;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(15_000);

            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), UTF_8), 2048);
            String requestLine = reader.readLine();
            if (TextUtils.isEmpty(requestLine)) {
                return;
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                return;
            }
            String method = parts[0].trim().toUpperCase(Locale.US);
            String pathAndQuery = parts[1].trim();

            String rangeHeader = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim();
                    String v = line.substring(colon + 1).trim();
                    if ("Range".equalsIgnoreCase(k)) {
                        rangeHeader = v;
                    }
                }
            }

            // Parse /s/<sessionId>/<hint>?u=<base64url>
            long sessionId = -1L;
            int qIdx = pathAndQuery.indexOf('?');
            String rawPath = qIdx >= 0 ? pathAndQuery.substring(0, qIdx) : pathAndQuery;
            String rawQuery = qIdx >= 0 ? pathAndQuery.substring(qIdx + 1) : "";

            String[] pathSegs = rawPath.split("/");
            if (pathSegs.length >= 3 && "s".equals(pathSegs[1])) {
                try {
                    sessionId = Long.parseLong(pathSegs[2]);
                } catch (NumberFormatException ignored) {
                }
            }

            String encodedTarget = null;
            for (String param : rawQuery.split("&")) {
                if (param.startsWith("u=")) {
                    encodedTarget = param.substring(2);
                    break;
                }
            }

            BufferedOutputStream out = new BufferedOutputStream(client.getOutputStream(), 32 * 1024);
            if (TextUtils.isEmpty(encodedTarget)) {
                writeSimpleError(out, 400, "Bad Request");
                return;
            }

            String targetUrl = new String(Base64.decode(encodedTarget, Base64.URL_SAFE), UTF_8).trim();
            Map<String, String> headers = sessionHeaders.get(sessionId);

            Request.Builder reqBuilder = new Request.Builder().url(targetUrl);
            if ("HEAD".equals(method)) {
                reqBuilder.head();
            } else {
                reqBuilder.get();
            }

            boolean hasUa = false;
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if ("User-Agent".equalsIgnoreCase(e.getKey())) {
                        hasUa = true;
                    }
                    reqBuilder.header(e.getKey(), e.getValue());
                }
            }
            if (!hasUa) {
                reqBuilder.header("User-Agent", "Mozilla/5.0 (Linux; Android 10; Android TV) AppleWebKit/537.36");
            }
            reqBuilder.header("Accept-Encoding", "identity");

            // Forward explicit byte ranges (e.g. HLS #EXT-X-BYTERANGE bytes=0-4095),
            // but ignore FFmpeg's default initial open "bytes=0-" so live MPEG-TS servers don't reject or
            // report bounded seekable ranges.
            if (!TextUtils.isEmpty(rangeHeader) && !"bytes=0-".equalsIgnoreCase(rangeHeader.trim())) {
                reqBuilder.header("Range", rangeHeader.trim());
            }

            upstreamResp = httpClient.newCall(reqBuilder.build()).execute();
            int code = upstreamResp.code();
            ResponseBody body = upstreamResp.body();

            if (!upstreamResp.isSuccessful() || body == null) {
                Log.w(TAG, "Upstream HTTP " + code + " for " + targetUrl);
                writeSimpleError(out, code >= 400 ? code : 502, "Upstream Error");
                return;
            }

            HttpUrl finalUrl = upstreamResp.request().url();
            String contentType = upstreamResp.header("Content-Type", "");
            if (contentType == null) contentType = "";

            boolean isHlsPlaylist = isM3u8Playlist(finalUrl, contentType);
            if (isHlsPlaylist && !"HEAD".equals(method)) {
                String playlistText = readBoundedUtf8(body.byteStream(), 512 * 1024);
                String rewritten = rewriteHlsPlaylist(playlistText, finalUrl, sessionId);
                byte[] payload = rewritten.getBytes(UTF_8);

                String respHeaders = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: application/vnd.apple.mpegurl\r\n"
                        + "Content-Length: " + payload.length + "\r\n"
                        + "Cache-Control: no-cache\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(respHeaders.getBytes(UTF_8));
                out.write(payload);
                out.flush();
                return;
            }

            // Streaming media / segment
            client.setSoTimeout(0);
            String outContentType = !TextUtils.isEmpty(contentType) ? contentType : "video/mp2t";
            long contentLen = body.contentLength();
            String statusLine = (code == 206) ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n";

            StringBuilder hdr = new StringBuilder(256);
            hdr.append(statusLine);
            hdr.append("Content-Type: ").append(outContentType).append("\r\n");
            if (contentLen >= 0) {
                hdr.append("Content-Length: ").append(contentLen).append("\r\n");
            }
            if (code == 206) {
                String contentRange = upstreamResp.header("Content-Range");
                if (!TextUtils.isEmpty(contentRange)) {
                    hdr.append("Content-Range: ").append(contentRange).append("\r\n");
                }
            }
            hdr.append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(UTF_8));
            out.flush();

            if ("HEAD".equals(method)) {
                return;
            }

            InputStream in = body.byteStream();
            byte[] buf = new byte[32 * 1024];
            int flushedBytes = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                // Flush aggressively during the first 256 KB so HiPlayer-FFMpeg stream probing completes fast
                if (flushedBytes < 256 * 1024) {
                    out.flush();
                    flushedBytes += n;
                }
            }
            out.flush();
        } catch (IOException ignored) {
            // Normal when MediaPlayer closes the socket on channel zap or stop
        } catch (Throwable t) {
            Log.w(TAG, "Proxy stream error: " + t.getMessage());
        } finally {
            if (upstreamResp != null) {
                try { upstreamResp.close(); } catch (Throwable ignored) {}
            }
            try { client.close(); } catch (Throwable ignored) {}
        }
    }

    private static boolean isM3u8Playlist(@NonNull HttpUrl url, @NonNull String contentType) {
        String ct = contentType.toLowerCase(Locale.US);
        if (ct.contains("mpegurl") || ct.contains("x-mpegurl")) {
            return true;
        }
        String path = url.encodedPath().toLowerCase(Locale.US);
        return path.endsWith(".m3u8");
    }

    @NonNull
    private static String readBoundedUtf8(@NonNull InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
            total += n;
            if (total >= maxBytes) break;
        }
        return new String(bos.toByteArray(), UTF_8);
    }

    @NonNull
    private String rewriteHlsPlaylist(@NonNull String playlist, @NonNull HttpUrl baseUrl, long sessionId) {
        String[] lines = playlist.split("\n");
        StringBuilder sb = new StringBuilder(playlist.length() + 512);
        for (String rawLine : lines) {
            String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                sb.append('\n');
                continue;
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.contains("URI=\"")) {
                    Matcher m = HLS_URI_ATTR_PATTERN.matcher(line);
                    StringBuffer replaced = new StringBuffer();
                    while (m.find()) {
                        String ref = m.group(1);
                        HttpUrl resolved = ref != null ? baseUrl.resolve(ref) : null;
                        String proxied = resolved != null ? buildProxyUrl(sessionId, resolved.toString()) : ref;
                        m.appendReplacement(replaced, "URI=\"" + Matcher.quoteReplacement(proxied) + "\"");
                    }
                    m.appendTail(replaced);
                    sb.append(replaced).append('\n');
                } else {
                    sb.append(line).append('\n');
                }
            } else {
                HttpUrl resolved = baseUrl.resolve(trimmed);
                if (resolved != null) {
                    sb.append(buildProxyUrl(sessionId, resolved.toString())).append('\n');
                } else {
                    sb.append(line).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static void writeSimpleError(@NonNull BufferedOutputStream out, int code, @NonNull String msg)
            throws IOException {
        String resp = "HTTP/1.1 " + code + " " + msg + "\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n\r\n";
        out.write(resp.getBytes(UTF_8));
        out.flush();
    }
}
