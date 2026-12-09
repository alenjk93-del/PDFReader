package com.ngo.pdfreader;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Locale;

/**
 * Tiny localhost HTTP server.
 * PDF.js in a WebView cannot open a local file via file:// (XHR + Range
 * requests are blocked), so the viewer and the document are served over
 * http://127.0.0.1:<port>/ . The document (/doc.pdf) supports Range
 * requests (206 Partial Content) which PDF.js uses for large files.
 * Nothing leaves the phone: the socket binds to loopback only.
 */
public class LocalHttpServer {
    private final AssetManager assets;
    private volatile File docFile;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;
    private int port;

    // Источник страниц для упрощённого просмотрщика (fallback):
    // MainActivity рендерит страницы PdfRenderer-ом, сервер только
    // отдаёт готовые данные. Нужен, когда PDF.js на телефоне
    // не запускается (например, старый WebView на Huawei).
    public interface PageSource {
        String docInfoJson();                    // {"pages":N,"name":"..."}
        byte[] pageJpeg(int page, int width);    // страница (1-based) или null
    }
    private volatile PageSource pageSource;

    public LocalHttpServer(Context ctx) {
        this.assets = ctx.getAssets();
    }

    public void setDocFile(File f) { this.docFile = f; }
    public void setPageSource(PageSource ps) { this.pageSource = ps; }

    public int getPort() { return port; }

    public void start() throws IOException {
        serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override public void run() {
                while (running) {
                    try {
                        final Socket s = serverSocket.accept();
                        new Thread(new Runnable() {
                            @Override public void run() { handle(s); }
                        }).start();
                    } catch (IOException e) {
                        if (running) { /* ignore, socket closed on stop */ }
                    }
                }
            }
        });
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
    }

    private static String mime(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".html")) return "text/html; charset=utf-8";
        if (p.endsWith(".css")) return "text/css; charset=utf-8";
        if (p.endsWith(".mjs") || p.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".pdf")) return "application/pdf";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".bcmap")) return "application/octet-stream";
        if (p.endsWith(".txt")) return "text/plain; charset=utf-8";
        return "application/octet-stream";
    }

    private void handle(Socket socket) {
        try {
            // Read request headers line by line until the blank line.
            // (A byte-by-byte CRLF scan is easy to get wrong and would hang
            // waiting for more input after the headers end.)
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream(), "UTF-8"));
            OutputStream out = socket.getOutputStream();
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) { socket.close(); return; }
            String range = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.US).startsWith("range:")) range = line.substring(6).trim();
            }
            String[] req = requestLine.split(" ");
            if (req.length < 2) { socket.close(); return; }
            String method = req[0];
            String rawPath = req[1];
            String path = rawPath.split("\\?")[0];
            String query = "";
            int qi = rawPath.indexOf('?');
            if (qi >= 0 && qi + 1 < rawPath.length()) query = rawPath.substring(qi + 1);
            try { path = URLDecoder.decode(path, "UTF-8"); } catch (Exception ignored) {}
            boolean isHead = "HEAD".equalsIgnoreCase(method);
            if ("/doc.pdf".equals(path)) {
                serveDoc(out, range, isHead);
            } else if ("/".equals(path)) {
                String body = "<html><head><meta http-equiv=\"refresh\" content=\"0; url=/home.html\"></head></html>";
                send(out, 200, "text/html; charset=utf-8", body.getBytes("UTF-8"), 0, -1, isHead);
            } else if (path.startsWith("/web/")) {
                serveAsset(out, "pdfjs/web/" + path.substring(5), isHead);
            } else if (path.startsWith("/build/")) {
                serveAsset(out, "pdfjs/build/" + path.substring(7), isHead);
            } else if ("/home.html".equals(path)) {
                serveAsset(out, "home.html", isHead);
            } else if ("/gallery.html".equals(path)) {
                serveAsset(out, "gallery.html", isHead);
            } else if ("/fallback.html".equals(path)) {
                serveAsset(out, "fallback.html", isHead);
            } else if ("/docinfo".equals(path)) {
                PageSource ps = pageSource;
                String json = ps != null ? ps.docInfoJson() : "{\"pages\":0}";
                send(out, 200, "application/json; charset=utf-8", json.getBytes("UTF-8"), 0, -1, isHead);
            } else if ("/pageimg".equals(path)) {
                servePageImg(out, query, isHead);
            } else {
                byte[] body = "Not found".getBytes("UTF-8");
                send(out, 404, "text/plain", body, 0, -1, isHead);
            }
            out.flush();
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void servePageImg(OutputStream out, String query, boolean isHead) throws IOException {
        int page = 0, width = 1080;
        for (String part : query.split("&")) {
            String[] kv = part.split("=", 2);
            if (kv.length != 2) continue;
            try {
                if ("n".equals(kv[0])) page = Integer.parseInt(kv[1]);
                else if ("w".equals(kv[0])) width = Integer.parseInt(kv[1]);
            } catch (NumberFormatException ignored) {}
        }
        PageSource ps = pageSource;
        byte[] jpg = (ps != null && page >= 1) ? ps.pageJpeg(page, width) : null;
        if (jpg == null) {
            byte[] body = "No page".getBytes("UTF-8");
            send(out, 404, "text/plain", body, 0, -1, isHead);
            return;
        }
        send(out, 200, "image/jpeg", jpg, 0, -1, isHead);
    }

    private void serveAsset(OutputStream out, String assetPath, boolean isHead) throws IOException {
        byte[] data;
        try {
            InputStream in = assets.open(assetPath);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[65536];
            int n;
            while ((n = in.read(tmp)) != -1) buf.write(tmp, 0, n);
            in.close();
            data = buf.toByteArray();
        } catch (IOException e) {
            byte[] body = "Not found".getBytes("UTF-8");
            send(out, 404, "text/plain", body, 0, -1, isHead);
            return;
        }
        send(out, 200, mime(assetPath), data, 0, -1, isHead);
    }

    private void serveDoc(OutputStream out, String range, boolean isHead) throws IOException {
        File f = docFile;
        if (f == null || !f.exists()) {
            byte[] body = "No document".getBytes("UTF-8");
            send(out, 404, "text/plain", body, 0, -1, isHead);
            return;
        }
        long len = f.length();
        long start = 0, end = len - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring(6).trim();
            String[] parts = spec.split("-", 2);
            try {
                if (!parts[0].isEmpty()) start = Long.parseLong(parts[0]);
                if (parts.length > 1 && !parts[1].isEmpty()) end = Long.parseLong(parts[1]);
                if (start < 0) start = 0;
                if (end >= len) end = len - 1;
                if (start <= end) partial = true;
            } catch (NumberFormatException ignored) {}
        }
        long count = end - start + 1;
        String headers = "HTTP/1.1 " + (partial ? "206 Partial Content" : "200 OK") + "\r\n"
                + "Content-Type: application/pdf\r\n"
                + "Accept-Ranges: bytes\r\n"
                + (partial ? "Content-Range: bytes " + start + "-" + end + "/" + len + "\r\n" : "")
                + "Content-Length: " + count + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes("UTF-8"));
        if (isHead) return;
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try {
            raf.seek(start);
            byte[] buf = new byte[65536];
            long left = count;
            while (left > 0) {
                int want = (int) Math.min(buf.length, left);
                int n = raf.read(buf, 0, want);
                if (n == -1) break;
                out.write(buf, 0, n);
                left -= n;
            }
        } finally {
            raf.close();
        }
    }

    private void send(OutputStream out, int code, String type, byte[] body,
                      long start, long end, boolean isHead) throws IOException {
        String status = code == 200 ? "200 OK" : code == 206 ? "206 Partial Content" : "404 Not Found";
        String headers = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Accept-Ranges: bytes\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes("UTF-8"));
        if (!isHead) out.write(body);
    }
}
