package local.tvnudge;

import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A very small HTTP/1.1 server: one request per connection, query-string or form parameters, JSON replies. */
final class HttpServer extends Thread {
    interface Routes {
        /** Returns null for an unknown path. */
        JSONObject handle(String path, Map<String, String> params) throws Exception;
    }

    private static final String TAG = "TvNudge";
    private static final int MAX_HEAD = 16 * 1024;
    private static final int MAX_BODY = 16 * 1024;

    private final int port;
    private final byte[] token;
    private final Routes routes;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private volatile boolean stopped;
    private volatile ServerSocket socket;

    HttpServer(int port, String token, Routes routes) {
        super("tvnudge-http");
        this.port = port;
        this.token = token.getBytes(StandardCharsets.UTF_8);
        this.routes = routes;
    }

    void shutdown() {
        stopped = true;
        ServerSocket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        pool.shutdownNow();
    }

    @Override
    public void run() {
        while (!stopped) {
            try (ServerSocket s = new ServerSocket()) {
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(port));
                socket = s;
                Log.i(TAG, "listening on port " + port);
                while (!stopped) {
                    Socket client = s.accept();
                    pool.execute(() -> serve(client));
                }
            } catch (IOException e) {
                if (stopped) return;
                Log.w(TAG, "server socket failed, retrying in 5s", e);
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private void serve(Socket client) {
        try (Socket c = client) {
            c.setSoTimeout(5000);
            InputStream in = new BufferedInputStream(c.getInputStream());
            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r?\n");
            String[] request = lines[0].split(" ");
            if (request.length < 2) {
                reply(c, 400, error("bad request"));
                return;
            }
            String headerToken = null;
            String contentType = "";
            int contentLength = 0;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon < 0) continue;
                String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = lines[i].substring(colon + 1).trim();
                if (name.equals("x-token")) headerToken = value;
                else if (name.equals("content-type")) contentType = value.toLowerCase(Locale.ROOT);
                else if (name.equals("content-length")) contentLength = parseInt(value);
            }
            if (contentLength < 0 || contentLength > MAX_BODY) {
                reply(c, 413, error("body too large"));
                return;
            }

            String target = request[1];
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            Map<String, String> params = new HashMap<>();
            if (q >= 0) parseForm(target.substring(q + 1), params);
            if (contentLength > 0) {
                byte[] body = new byte[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = in.read(body, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                if (contentType.startsWith("application/x-www-form-urlencoded")) {
                    parseForm(new String(body, 0, read, StandardCharsets.UTF_8), params);
                }
            }

            String given = headerToken != null ? headerToken : params.get("token");
            if (given == null || !MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), token)) {
                reply(c, 401, error("missing or wrong token"));
                return;
            }
            params.remove("token");

            JSONObject result;
            try {
                result = routes.handle(path, params);
            } catch (Exception e) {
                Log.w(TAG, "request failed: " + path, e);
                reply(c, 500, error(String.valueOf(e)));
                return;
            }
            if (result == null) reply(c, 404, error("unknown path " + path));
            else reply(c, result.optBoolean("ok", true) ? 200 : 400, result);
        } catch (Exception e) {
            Log.w(TAG, "connection failed", e);
        }
    }

    /** Reads up to the blank line that ends the headers. Returns null when the client sent nothing usable. */
    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int state = 0; // how much of \r\n\r\n (or \n\n) has been seen
        while (out.size() < MAX_HEAD) {
            int b = in.read();
            if (b < 0) return null;
            out.write(b);
            if (b == '\n') {
                if (state >= 1) return out.toString("ISO-8859-1").trim();
                state = 1;
            } else if (b != '\r') {
                state = 0;
            }
        }
        return null;
    }

    private static void parseForm(String form, Map<String, String> into) {
        for (String pair : form.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), "UTF-8");
                String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                into.put(key, value);
            } catch (Exception ignored) {
                // a malformed %-escape: skip this parameter
            }
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static JSONObject error(String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", message);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static void reply(Socket c, int status, JSONObject body) throws IOException {
        String reason = status == 200 ? "OK" : status == 401 ? "Unauthorized" : status == 404 ? "Not Found" : "Error";
        byte[] payload = (body.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = c.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(payload);
        out.flush();
    }
}
