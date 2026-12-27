package io.github.abdurazaaqmohammed.mcp;

import com.google.gson.JsonElement;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import io.github.abdurazaaqmohammed.util.misc.MpTestLog;

/**
 * Minimal HTTP/1.1 server hosting the MCP endpoint. Two transports are served:
 *
 * - Streamable HTTP at {@code /mcp}: POST a JSON-RPC request (single or batch),
 *   get a {@code application/json} response (the MCP spec allows either JSON
 *   or an SSE stream for a request/response cycle). GET opens an SSE
 *   keep-alive stream for server-initiated messages; DELETE ends a session.
 * - Legacy SSE at {@code /sse}: GET opens an SSE stream, an {@code endpoint}
 *   event points clients at {@code /message?sessionId=...}, and POSTs to that
 *   endpoint are answered on the stream as {@code message} events.
 *
 * Chosen over a library because the app's HTTP needs here are tiny and
 * dependency-free: one listener socket, one thread per connection, bodies read
 * by Content-Length, every request answered then closed (except SSE streams).
 */
public class McpHttpServer {

    public interface JsonRpcHandler {
        JsonElement[] handle(JsonElement[] requests, String sessionId);
    }

    public static final int MAX_BODY_BYTES = 64 * 1024 * 1024;
    /** Pre-auth request limits: a slow or oversized request must not be able
     *  to pin threads/memory before the token check runs. */
    static final int MAX_HEADER_LINE_BYTES = 8 * 1024;
    static final int MAX_HEADERS = 100;
    static final int MAX_HEADER_BYTES = 64 * 1024;
    static final int READ_TIMEOUT_MS = 30_000;
    static final int MAX_CONNECTIONS = 64;

    private final int port;
    private final InetAddress bindAddress;
    private final String authToken;
    private final JsonRpcHandler handler;
    // shortcut: per-instance pool because stop() calls pool.shutdownNow() to
    // interrupt keep-alive SSE threads and close their sockets promptly; a
    // shared pool must never be shut down, so it cannot replace this. Upgrade
    // when stop() can cancel per-task futures on a shared pool instead.
    private final ExecutorService pool = new ThreadPoolExecutor(
            0, MAX_CONNECTIONS, 60L, TimeUnit.SECONDS, new SynchronousQueue<>());

    private ServerSocket serverSocket;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong requestCount = new AtomicLong();

    /** Live legacy-SSE streams by session id. */
    private final Map<String, SseSession> sseSessions = new ConcurrentHashMap<>();

    /**
     * Every accepted client socket. Stop closes them all. A slow client that
     * connected before a restart must not finish its request with the old
     * token or the old path policy after the restart.
     */
    private final Set<Socket> clientSockets = ConcurrentHashMap.newKeySet();

    /** @param bindAddress null binds all interfaces (LAN); pass the
     *  loopback address to keep the server on-device only. */
    public McpHttpServer(int port, InetAddress bindAddress, String authToken,
                         JsonRpcHandler handler) {
        this.port = port;
        this.bindAddress = bindAddress;
        this.authToken = authToken;
        this.handler = handler;
    }

    public static class HttpException extends RuntimeException {
        public final int status;
        public HttpException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public void start() throws IOException {
        String bind = bindAddress == null ? "0.0.0.0" : bindAddress.getHostAddress();
        try {
            serverSocket = new ServerSocket(port, 50, bindAddress);
        } catch (IOException e) {
            MpTestLog.log("mcp", "bind fail addr=" + bind + " port=" + port
                    + " auth=" + (authToken != null && !authToken.isEmpty())
                    + " error=" + e.getClass().getSimpleName()
                    + ": " + MpTestLog.escape(String.valueOf(e.getMessage())));
            throw e;
        }
        running.set(true);
        MpTestLog.log("mcp", "bind ok addr=" + bind
                + " port=" + serverSocket.getLocalPort()
                + " auth=" + (authToken != null && !authToken.isEmpty()));

        // shortcut: dedicated acceptor thread blocked in accept() for the
        // listener socket's whole lifetime; a pooled worker holds no
        // cancellation advantage here. Upgrade only if AppExecutors gains a
        // named long-lived task factory.
        Thread acceptor = new Thread(this::acceptLoop, "McpServer-Acceptor");
        acceptor.setDaemon(false);
        acceptor.start();
    }

    public void stop() {
        boolean wasRunning = running.getAndSet(false);
        if (wasRunning) {
            MpTestLog.log("mcp", "http stop port=" + port
                    + " clients=" + clientSockets.size()
                    + " sseSessions=" + sseSessions.size());
        }
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        for (SseSession session : sseSessions.values()) {
            session.close();
        }
        sseSessions.clear();
        // Close accepted clients too, not only the listener and the SSE
        // streams. Closing a socket wakes a thread that blocks on its read.
        // The old token and the old path policy die with the connection.
        for (Socket socket : clientSockets) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        clientSockets.clear();
        pool.shutdownNow();
    }

    public boolean isRunning() {
        return running.get();
    }

    public long getRequestCount() {
        return requestCount.get();
    }

    public int getPort() {
        return port;
    }

    public static String lanAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface nif : Collections.list(interfaces)) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr.isSiteLocalAddress()) return addr.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket socket = serverSocket.accept();
                clientSockets.add(socket);
                if (!running.get()) {
                    // Stop ran while accept blocked. Do not serve a client
                    // that the stop sweep may have missed.
                    MpTestLog.log("mcp", "client reject reason=stopping remote="
                            + socket.getRemoteSocketAddress());
                    clientSockets.remove(socket);
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                    break;
                }
                try {
                    pool.execute(() -> serve(socket));
                } catch (RejectedExecutionException e) {
                    // Connection cap reached; refuse instead of queueing
                    // unbounded work (or killing the acceptor thread).
                    MpTestLog.log("mcp", "client reject reason=connection-cap remote="
                            + socket.getRemoteSocketAddress() + " limit=" + MAX_CONNECTIONS);
                    clientSockets.remove(socket);
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            } catch (SocketException e) {
                break; // listener closed
            } catch (IOException e) {
                if (running.get()) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
        }
    }

    private static final class Request {
        String method;
        String path;
        Map<String, String> headers;
        byte[] body;
    }

    private void serve(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            // Bound how long a client may take to send its request; SSE
            // streams clear this once authenticated and established.
            socket.setSoTimeout(READ_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            Request request = readHeaders(in);
            if (request == null) {
                writeSimple(socket, 400, "text/plain", "Bad request");
                return;
            }
            requestCount.incrementAndGet();
            String lowerPath = request.path.toLowerCase(Locale.ROOT);
            if ("OPTIONS".equals(request.method)) {
                // CORS preflight carries no credentials and reveals nothing;
                // answer it before auth so browser MCP clients can connect.
                writeSimple(socket, 204, "text/plain", "");
                return;
            }
            boolean authRequired = authToken != null && !authToken.isEmpty();
            if (authRequired && !tokenMatches(request.headers.get("authorization"))) {
                MpTestLog.log("mcp", "client reject auth=failed status=401 method="
                        + request.method + " remote=" + socket.getRemoteSocketAddress());
                writeSimple(socket, 401, "text/plain", "Unauthorized");
                return;
            }
            if (!authRequired && !browserRequestAllowed(request)) {
                // Loopback no-auth mode: a browser page must not be able to
                // drive the file tools via DNS rebinding / CSRF. Native MCP
                // clients send no Origin and use an IP/localhost Host.
                MpTestLog.log("mcp", "client reject auth=disabled-browser-guard status=403 method="
                        + request.method + " remote=" + socket.getRemoteSocketAddress());
                writeSimple(socket, 403, "text/plain", "Forbidden");
                return;
            }
            if (!running.get()) {
                // Stop or restart landed while this client sent its headers.
                // Do not dispatch with the old token or the old path policy.
                MpTestLog.log("mcp", "client reject reason=stopped-after-headers auth="
                        + (authRequired ? "ok" : "disabled") + " method=" + request.method
                        + " remote=" + socket.getRemoteSocketAddress());
                return;
            }
            MpTestLog.log("mcp", "client accept auth=" + (authRequired ? "ok" : "disabled")
                    + " method=" + request.method
                    + " remote=" + socket.getRemoteSocketAddress());
            // Body is read only after auth, so an unauthenticated client
            // cannot make us buffer up to MAX_BODY_BYTES.
            request.body = readBody(in, request.headers);
            if (!running.get()) {
                MpTestLog.log("mcp", "client reject reason=stopped-after-body method="
                        + request.method + " remote=" + socket.getRemoteSocketAddress());
                return;
            }
            if (lowerPath.equals("/mcp")) {
                serveStreamableHttp(socket, request);
            } else if (lowerPath.equals("/sse")) {
                serveLegacySse(socket, request);
            } else if (lowerPath.startsWith("/message")) {
                serveLegacyMessage(socket, request);
            } else if (lowerPath.equals("/") || lowerPath.isEmpty()) {
                writeSimple(socket, 200, "text/plain",
                        "MP Manager MCP Server. Streamable HTTP: POST /mcp (or legacy SSE: GET /sse)");
            } else {
                writeSimple(socket, 404, "text/plain", "Not found");
            }
        } catch (HttpException e) {
            writeSimple(socket, e.status, "text/plain", String.valueOf(e.getMessage()));
        } catch (IOException e) {
            // client went away or connection broke; nothing to do
        } catch (Throwable e) {
            try {
                writeSimple(socket, 500, "text/plain", "Internal error: " + e);
            } catch (Exception ignored) {
            }
        } finally {
            clientSockets.remove(socket);
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private boolean tokenMatches(String authorization) {
        if (authorization == null) return false;
        String value = authorization.trim();
        if (value.length() > 7 && value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            value = value.substring(7).trim();
        }
        return java.security.MessageDigest.isEqual(
                value.getBytes(StandardCharsets.UTF_8),
                authToken.getBytes(StandardCharsets.UTF_8));
    }

    /** No-auth (loopback) guard: reject browser-originated requests. */
    private static boolean browserRequestAllowed(Request request) {
        if (request.headers.containsKey("origin")) return false;
        String host = request.headers.get("host");
        if (host == null) return true; // HTTP/1.0 native client
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            h = end > 0 ? h.substring(1, end) : h;
        } else {
            int colon = h.lastIndexOf(':');
            if (colon > 0) h = h.substring(0, colon);
        }
        return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("::1");
    }

    private void serveStreamableHttp(Socket socket, Request request) throws IOException {
        if ("OPTIONS".equals(request.method)) {
            // Browser-based MCP clients preflight; CORS headers are in every response.
            writeSimple(socket, 204, "text/plain", "");
            return;
        }
        if ("DELETE".equals(request.method)) {
            writeSimple(socket, 200, "text/plain", "Session ended");
            return;
        }
        if ("GET".equals(request.method)) {
            // Server-initiated SSE stream; we have no subscriptions, so it is a
            // keep-alive channel that closes when the client hangs up.
            socket.setSoTimeout(0); // established stream: no read deadline
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream\r\n"
                    + "Cache-Control: no-cache\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            keepAliveStream(out);
            return;
        }
        if (!"POST".equals(request.method)) {
            writeSimple(socket, 405, "text/plain", "Method not allowed");
            return;
        }
        String ct = request.headers.get("content-type");
        if (ct != null && ct.toLowerCase(Locale.ROOT).contains("application/json")) {
            // ok
        }
        JsonElement[] parsed = McpJson.parseArrayOrObject(new String(request.body, StandardCharsets.UTF_8));
        if (parsed == null) {
            writeSimple(socket, 400, "application/json",
                    "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"Parse error\"}}");
            return;
        }
        String sessionId = request.headers.get("mcp-session-id");
        JsonElement[] responses = handler.handle(parsed, sessionId);
        if (responses.length == 0) {
            // Notifications only: 202 Accepted with no body.
            writeSimple(socket, 202, "text/plain", "Accepted");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (JsonElement response : responses) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(response.toString());
        }
        String newSession = sessionId != null ? sessionId : UUID.randomUUID().toString();
        writeSimple(socket, 200, "application/json", sb.toString(), newSession);
    }

    private void serveLegacySse(Socket socket, Request request) throws IOException {
        if (!"GET".equals(request.method)) {
            writeSimple(socket, 405, "text/plain", "Method not allowed");
            return;
        }
        String sessionId = UUID.randomUUID().toString();
        socket.setSoTimeout(0); // established stream: no read deadline
        OutputStream out = socket.getOutputStream();
        out.write(("HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        SseSession session = new SseSession(out);
        sseSessions.put(sessionId, session);
        try {
            sendSseEvent(out, "endpoint", "/message?sessionId=" + sessionId);
            keepAliveStream(out);
        } finally {
            sseSessions.remove(sessionId);
            session.close();
        }
    }

    private void serveLegacyMessage(Socket socket, Request request) throws IOException {
        if (!"POST".equals(request.method)) {
            writeSimple(socket, 405, "text/plain", "Method not allowed");
            return;
        }
        String query = request.path.contains("?") ? request.path.substring(request.path.indexOf('?') + 1) : "";
        String sessionId = null;
        for (String pair : query.split("&")) {
            if (pair.startsWith("sessionId=")) sessionId = pair.substring("sessionId=".length());
        }
        JsonElement[] parsed = McpJson.parseArrayOrObject(new String(request.body, StandardCharsets.UTF_8));
        if (parsed == null) {
            writeSimple(socket, 400, "application/json",
                    "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"Parse error\"}}");
            return;
        }
        JsonElement[] responses = handler.handle(parsed, sessionId);
        SseSession session = sessionId != null ? sseSessions.get(sessionId) : null;
        if (session != null && responses.length > 0) {
            for (JsonElement response : responses) {
                session.send(response.toString());
            }
        }
        writeSimple(socket, 202, "text/plain", "Accepted");
    }

    /** Writes ": ping" comments every ~15s until the stream dies or the server stops. */
    private void keepAliveStream(OutputStream out) {
        try {
            while (running.get()) {
                Thread.sleep(15000);
                out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // client disconnected
        }
    }

    private static void sendSseEvent(OutputStream out, String event, String data) throws IOException {
        out.write(("event: " + event + "\ndata: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static final class SseSession {
        private final OutputStream out;
        private volatile boolean open = true;

        SseSession(OutputStream out) {
            this.out = out;
        }

        synchronized void send(String json) {
            if (!open) return;
            try {
                sendSseEvent(out, "message", json);
            } catch (IOException e) {
                open = false;
            }
        }

        void close() {
            open = false;
        }
    }

    /** Reads one CRLF-terminated header line straight from the raw stream, so the
     *  body that follows is never swallowed by a read-ahead buffer. */
    private static String readRawLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') {
                line.write(b);
                if (line.size() > MAX_HEADER_LINE_BYTES) {
                    throw new HttpException(431, "Header line too large");
                }
            }
        }
        return line.toString("UTF-8");
    }

    /** Request line + headers only; the body is read after auth. */
    private static Request readHeaders(InputStream in) throws IOException {
        String line = readRawLine(in);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        Request request = new Request();
        request.method = parts[0].toUpperCase(Locale.ROOT);
        request.path = parts[1];
        Map<String, String> headers = new HashMap<>();
        int headerBytes = 0;
        while ((line = readRawLine(in)) != null && !line.isEmpty()) {
            headerBytes += line.length() + 2;
            if (headers.size() >= MAX_HEADERS || headerBytes > MAX_HEADER_BYTES) {
                throw new HttpException(431, "Headers too large");
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        line.substring(colon + 1).trim());
            }
        }
        request.headers = headers;
        request.body = new byte[0];
        return request;
    }

    private static byte[] readBody(InputStream in, Map<String, String> headers)
            throws IOException {
        int length = 0;
        String cl = headers.get("content-length");
        if (cl != null) {
            try {
                length = Math.max(0, Integer.parseInt(cl.trim()));
            } catch (NumberFormatException e) {
                throw new HttpException(400, "Bad content-length");
            }
        }
        if (length > MAX_BODY_BYTES) {
            throw new HttpException(413, "Body too large (limit " + MAX_BODY_BYTES + " bytes)");
        }
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n < 0) break;
            read += n;
        }
        if (read < length) {
            throw new HttpException(400, "Truncated body");
        }
        return body;
    }

    private static void writeSimple(Socket socket, int status, String contentType, String body) {
        writeSimple(socket, status, contentType, body, null);
    }

    private static void writeSimple(Socket socket, int status, String contentType, String body, String sessionId) {
        try {
            OutputStream out = socket.getOutputStream();
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
            head.append("Content-Type: ").append(contentType).append("; charset=utf-8\r\n");
            head.append("Content-Length: ").append(bytes.length).append("\r\n");
            head.append("Cache-Control: no-cache\r\n");
            head.append("Access-Control-Allow-Origin: *\r\n");
            head.append("Access-Control-Allow-Headers: Authorization, Content-Type, Mcp-Session-Id, Mcp-Protocol-Version, Last-Event-ID\r\n");
            head.append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n");
            if (sessionId != null) {
                head.append("Mcp-Session-Id: ").append(sessionId).append("\r\n");
            }
            head.append("Connection: close\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.UTF_8));
            out.write(bytes);
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 403: return "Forbidden";
            case 413: return "Payload Too Large";
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            default: return "Status " + status;
        }
    }
}
