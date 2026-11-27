package io.github.may447.chatdemo;

import android.content.res.AssetManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 只读静态资源服务：把 APK 里的 assets/www 通过 http://127.0.0.1:PORT 暴露给 WebView。
 *
 * <p>用 HTTP 而不是 file:// 是为了让页面拥有正常的 origin（IndexedDB、localStorage、
 * getUserMedia 都需要安全上下文；127.0.0.1 被视为可信来源）。
 */
final class AssetServer {

    private static final String TAG = "AssetServer";
    private static final Map<String, String> MIME_TYPES = new HashMap<>();

    static {
        MIME_TYPES.put("html", "text/html; charset=utf-8");
        MIME_TYPES.put("htm", "text/html; charset=utf-8");
        MIME_TYPES.put("js", "application/javascript; charset=utf-8");
        MIME_TYPES.put("mjs", "application/javascript; charset=utf-8");
        MIME_TYPES.put("css", "text/css; charset=utf-8");
        MIME_TYPES.put("json", "application/json; charset=utf-8");
        MIME_TYPES.put("map", "application/json; charset=utf-8");
        MIME_TYPES.put("txt", "text/plain; charset=utf-8");
        MIME_TYPES.put("md", "text/plain; charset=utf-8");
        MIME_TYPES.put("xml", "application/xml; charset=utf-8");
        MIME_TYPES.put("svg", "image/svg+xml");
        MIME_TYPES.put("png", "image/png");
        MIME_TYPES.put("jpg", "image/jpeg");
        MIME_TYPES.put("jpeg", "image/jpeg");
        MIME_TYPES.put("webp", "image/webp");
        MIME_TYPES.put("gif", "image/gif");
        MIME_TYPES.put("ico", "image/x-icon");
        MIME_TYPES.put("woff", "font/woff");
        MIME_TYPES.put("woff2", "font/woff2");
        MIME_TYPES.put("ttf", "font/ttf");
        MIME_TYPES.put("otf", "font/otf");
        MIME_TYPES.put("mp3", "audio/mpeg");
        MIME_TYPES.put("wav", "audio/wav");
        MIME_TYPES.put("ogg", "audio/ogg");
        MIME_TYPES.put("m4a", "audio/mp4");
        MIME_TYPES.put("mp4", "video/mp4");
        MIME_TYPES.put("webm", "video/webm");
        MIME_TYPES.put("pdf", "application/pdf");
        MIME_TYPES.put("zip", "application/zip");
    }

    private final AssetManager assets;
    private final String assetRoot;
    private final DownloadStore downloads;

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptor;

    AssetServer(AssetManager assets, String assetRoot, DownloadStore downloads) {
        this.assets = assets;
        this.assetRoot = assetRoot;
        this.downloads = downloads;
    }

    /**
     * 在 127.0.0.1 上监听并返回端口；port 传 0 表示随机端口。
     *
     * <p>WebView 的 localStorage / IndexedDB 按 origin 隔离，而 origin 包含端口。
     * 每次启动都换端口等于每次都换一个空存储，所以主界面必须固定端口。
     */
    synchronized int start(int port) throws IOException {
        serverSocket = new ServerSocket(port, 64, InetAddress.getByName("127.0.0.1"));
        running = true;
        acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "chat-demo-asset-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
        return serverSocket.getLocalPort();
    }

    synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // 关闭失败不影响退出
            }
            serverSocket = null;
        }
        if (acceptor != null) {
            acceptor.interrupt();
            acceptor = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            final Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept failed", e);
                }
                continue;
            }
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    handle(socket);
                }
            }, "chat-demo-asset-" + socket.getLocalPort());
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            // 读完请求头，顺便记下 Content-Length（导出上传时按长度读 body，不能读到 EOF）
            long contentLength = -1;
            while (true) {
                String header = readLine(in);
                if (header == null || header.isEmpty()) {
                    break;
                }
                int colon = header.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                if (header.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                    try {
                        contentLength = Long.parseLong(header.substring(colon + 1).trim());
                    } catch (NumberFormatException ignored) {
                        contentLength = -1;
                    }
                }
            }

            String[] parts = requestLine.split(" ", 3);
            if (parts.length < 2) {
                sendError(out, 400, "Bad Request");
                return;
            }
            String method = parts[0];
            String target = parts[1];
            if ("POST".equals(method)) {
                handleDownload(in, out, target, contentLength);
                return;
            }
            boolean headOnly = "HEAD".equals(method);
            if (!"GET".equals(method) && !headOnly) {
                sendError(out, 405, "Method Not Allowed");
                return;
            }

            String path = resolve(target);
            if (path == null) {
                sendError(out, 404, "Not Found");
                return;
            }

            byte[] body;
            try {
                InputStream assetStream = assets.open(assetRoot + path);
                try {
                    body = readFully(assetStream);
                } finally {
                    assetStream.close();
                }
            } catch (IOException missing) {
                sendError(out, 404, "Not Found");
                return;
            }

            writeResponse(out, path, body, headOnly);
        } catch (Throwable t) {
            Log.w(TAG, "request handling failed", t);
            try {
                socket.close();
            } catch (IOException ignored) {
                // 忽略
            }
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 忽略
            }
        }
    }

    /** 页面导出把 zip POST 到 /__download，按 Content-Length 流式写进系统下载目录。 */
    private void handleDownload(InputStream in, OutputStream out, String target, long contentLength)
            throws IOException {
        int queryIndex = target.indexOf('?');
        String path = queryIndex < 0 ? target : target.substring(0, queryIndex);
        if (!"/__download".equals(path)) {
            sendError(out, 404, "Not Found");
            return;
        }
        if (downloads == null) {
            sendError(out, 500, "Download Not Supported");
            return;
        }
        String query = queryIndex < 0 ? "" : target.substring(queryIndex + 1);
        String name = queryParam(query, "name");
        String type = queryParam(query, "type");
        InputStream body = contentLength >= 0
                ? new ContentLengthInputStream(in, contentLength) : in;
        try {
            String saved = downloads.save(name, type, body);
            sendJson(out, "{\"ok\":true,\"name\":\"" + escapeJson(saved) + "\"}");
        } catch (Throwable failure) {
            Log.w(TAG, "download save failed", failure);
            sendError(out, 500, "Save Failed");
        }
    }

    private static String queryParam(String query, String key) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            if (equals <= 0) {
                continue;
            }
            if (!pair.substring(0, equals).equals(key)) {
                continue;
            }
            try {
                return URLDecoder.decode(pair.substring(equals + 1), "UTF-8");
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    private static String escapeJson(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char current = value.charAt(i);
            switch (current) {
                case '"':
                    escaped.append("\\\"");
                    break;
                case '\\':
                    escaped.append("\\\\");
                    break;
                case '\n':
                    escaped.append("\\n");
                    break;
                case '\r':
                    escaped.append("\\r");
                    break;
                case '\t':
                    escaped.append("\\t");
                    break;
                default:
                    if (current < 0x20) {
                        escaped.append(String.format(Locale.ROOT, "\\u%04x", (int) current));
                    } else {
                        escaped.append(current);
                    }
            }
        }
        return escaped.toString();
    }

    private static void sendJson(OutputStream out, String json) throws IOException {
        byte[] body = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] head = ("HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n"
                + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.write(head);
        out.write(body);
        out.flush();
    }

    /** 只读到 Content-Length 指定的字节数，避免读完 body 后继续等连接关闭。 */
    private static final class ContentLengthInputStream extends FilterInputStream {

        private long remaining;

        ContentLengthInputStream(InputStream in, long length) {
            super(in);
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int value = super.read();
            if (value >= 0) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int read = super.read(buffer, offset, (int) Math.min(length, remaining));
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }
    }

    /** 把请求路径规范成 assets 内的绝对路径；非法路径返回 null。 */
    private static String resolve(String target) {
        String path = target;
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        int fragment = path.indexOf('#');
        if (fragment >= 0) {
            path = path.substring(0, fragment);
        }
        try {
            path = URLDecoder.decode(path, "UTF-8");
        } catch (Exception e) {
            return null;
        }
        if (!path.startsWith("/")) {
            return null;
        }
        if (path.contains("..") || path.contains("\\")) {
            return null;
        }
        if (path.equals("/") || path.isEmpty()) {
            return "/index.html";
        }
        return path;
    }

    private static void writeResponse(OutputStream out, String path, byte[] body, boolean headOnly)
            throws IOException {
        String type = mimeTypeOf(path);
        byte[] head = ("HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache, no-store, must-revalidate\r\n"
                + "Pragma: no-cache\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: close\r\n"
                + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.write(head);
        if (!headOnly) {
            out.write(body);
        }
        out.flush();
    }

    private static void sendError(OutputStream out, int status, String reason) throws IOException {
        byte[] body = (reason + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] head = ("HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n"
                + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.write(head);
        out.write(body);
        out.flush();
    }

    private static String mimeTypeOf(String path) {
        int dot = path.lastIndexOf('.');
        int slash = path.lastIndexOf('/');
        if (dot < 0 || dot < slash) {
            return "application/octet-stream";
        }
        String extension = path.substring(dot + 1).toLowerCase(Locale.ROOT);
        String type = MIME_TYPES.get(extension);
        return type == null ? "application/octet-stream" : type;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder(160);
        int current;
        while ((current = in.read()) != -1) {
            if (current == '\n') {
                return line.toString();
            }
            if (current == '\r') {
                continue;
            }
            line.append((char) current);
            if (line.length() > 4096) {
                throw new IOException("request line too long");
            }
        }
        return line.length() == 0 ? null : line.toString();
    }

    private static byte[] readFully(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096);
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) != -1) {
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }
}
