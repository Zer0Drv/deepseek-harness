package io.github.zer0drv.dsh.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.zer0drv.dsh.core.Harness;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.github.zer0drv.dsh.core.Json.MAPPER;

/** Per-process, loopback-only browser profile. All stateful calls require an authenticated cookie. */
public final class WebServer implements AutoCloseable {
    private static final String HOST = "127.0.0.1";
    private static final int MAX_REQUEST_BYTES = 256 * 1024;
    private final Harness harness;
    private final Path cwd;
    private final int port;
    private final boolean demo;
    private final String launchToken = token();
    private final String browserSecret = token();
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Turn> running = new ConcurrentHashMap<>();
    private HttpServer server;

    public WebServer(Harness harness, Path cwd, int port) {
        this(harness, cwd, port, false);
    }

    public WebServer(Harness harness, Path cwd, int port, boolean demo) {
        this.harness = Objects.requireNonNull(harness);
        this.cwd = cwd.toAbsolutePath().normalize();
        this.port = port;
        this.demo = demo;
    }

    public synchronized int start() throws IOException {
        if (server != null) throw new IllegalStateException("Already started");
        server = HttpServer.create(new InetSocketAddress(HOST, port), 32);
        server.createContext("/", this::handle);
        server.setExecutor(requests);
        server.start();
        return server.getAddress().getPort();
    }

    public String launchUrl() {
        return "http://" + authority() + "/?token=" + launchToken;
    }

    private String authority() {
        return HOST + ":" + server.getAddress().getPort();
    }

    String cookie() {
        return "dsh_java_" + server.getAddress().getPort() + "=" + browserSecret;
    }

    private static String token() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Content-Security-Policy", "default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'");
            try {
                dispatch(exchange);
            } catch (Exception failure) {
                if (exchange.getResponseCode() == -1) error(exchange, 500, "操作未完成，请检查服务配置。");
            }
        }
    }

    private void dispatch(HttpExchange ex) throws Exception {
        var request = ex.getRequestHeaders();
        String origin = request.getFirst("Origin");
        if (!authority().equals(request.getFirst("Host"))
                || (origin != null && !origin.equals("http://" + authority()))
                || "cross-site".equals(request.getFirst("Sec-Fetch-Site"))) {
            error(ex, 403, "仅接受本地同源请求。");
            return;
        }

        String path = ex.getRequestURI().getRawPath();
        String method = ex.getRequestMethod();
        if (method.equals("GET") && path.equals("/") && ("token=" + launchToken).equals(ex.getRequestURI().getRawQuery())) {
            ex.getResponseHeaders().set("Set-Cookie", cookie() + "; Path=/; HttpOnly; SameSite=Strict");
            ex.getResponseHeaders().set("Location", "/");
            ex.sendResponseHeaders(303, -1);
            return;
        }
        String cookies = request.getFirst("Cookie");
        if (cookies == null || !java.util.Arrays.asList(cookies.split(";\\s*")).contains(cookie())) {
            error(ex, 401, "请使用终端显示的完整启动地址打开页面。");
            return;
        }

        if (method.equals("GET")) {
            switch (path) {
                case "/" -> asset(ex, "index.html", "text/html");
                case "/chat.css" -> asset(ex, "chat.css", "text/css");
                case "/chat.js" -> asset(ex, "chat.js", "text/javascript");
                case "/mark.svg" -> asset(ex, "mark.svg", "image/svg+xml");
                case "/api/sessions" -> {
                    var result = MAPPER.createObjectNode().put("cwd", cwd.toString()).put("demo", demo);
                    result.put("model", harness.model());
                    result.set("models", MAPPER.valueToTree(harness.models()));
                    result.set("sessions", harness.list(cwd));
                    json(ex, 200, result);
                }
                case "/api/archived" -> json(ex, 200, harness.archived(cwd));
                default -> error(ex, 404, "未找到此资源。");
            }
            return;
        }
        if (!method.equals("POST")) {
            error(ex, 405, "请求方式不支持。");
            return;
        }
        String type = request.getFirst("Content-Type");
        if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
            error(ex, 415, "请发送 JSON。");
            return;
        }
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
        if (bytes.length > MAX_REQUEST_BYTES) {
            error(ex, 413, "消息过长，请分段发送。");
            return;
        }
        JsonNode body;
        try {
            body = MAPPER.readTree(bytes);
        } catch (IOException invalid) {
            body = null;
        }
        if (body == null || !body.isObject()) {
            error(ex, 400, "请求内容需要是 JSON 对象。");
            return;
        }
        String id = body.path("id").asText("");
        if (!path.equals("/api/create") && !id.matches("[a-zA-Z0-9_-]{1,128}")) {
            error(ex, 400, "会话编号无效。");
            return;
        }
        switch (path) {
            case "/api/create" -> json(ex, 201, MAPPER.createObjectNode().put("id", harness.create(cwd)));
            case "/api/attach" -> {
                if (!id.matches("react-[a-f0-9]{64}")) {
                    error(ex, 400, "无效的关联对话编号。");
                    return;
                }
                boolean exists = false;
                for (var entry : harness.list(cwd)) {
                    if (id.equals(entry.path("id").asText())) {
                        exists = true;
                        break;
                    }
                }
                if (!exists && !id.equals(harness.create(id, cwd))) {
                    error(ex, 409, "无法绑定此会话。");
                    return;
                }
                json(ex, 200, MAPPER.createObjectNode().put("id", id));
            }
            case "/api/history" -> json(ex, 200, harness.history(id, cwd));
            case "/api/events" -> {
                JsonNode after = body.path("after");
                JsonNode limit = body.path("limit");
                if ((body.has("after") && (!after.isIntegralNumber() || !after.canConvertToLong() || after.longValue() < -1))
                        || (body.has("limit") && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                        || limit.intValue() < 1 || limit.intValue() > 1000))) {
                    error(ex, 400, "事件游标或每页数量无效。");
                    return;
                }
                json(ex, 200, harness.events(id, cwd, after.asLong(-1), limit.asInt(100)));
            }
            case "/api/archive", "/api/restore" -> {
                if (running.containsKey(id)) {
                    error(ex, 409, "请等待回复完成再更改归档状态。");
                    return;
                }
                boolean archive = path.equals("/api/archive");
                if (archive) harness.archive(id, cwd);
                else harness.restore(id, cwd);
                json(ex, 200, MAPPER.createObjectNode().put("id", id).put("archived", archive));
            }
            case "/api/prompt" -> {
                String prompt = body.path("prompt").textValue();
                if (prompt == null || prompt.isBlank()) {
                    error(ex, 400, "请输入问题。");
                    return;
                }
                String model = body.path("model").textValue();
                if (model != null && !harness.models().contains(model)) {
                    error(ex, 400, "模型不可用。");
                    return;
                }
                stream(ex, new Turn(id, prompt, model));
            }
            case "/api/cancel" -> {
                Turn turn = running.get(id);
                if (turn != null) turn.cancel();
                json(ex, 200, MAPPER.createObjectNode().put("cancelled", turn != null));
            }
            default -> error(ex, 404, "未知请求。");
        }
    }

    private static void asset(HttpExchange ex, String name, String type) throws IOException {
        try (var stream = WebServer.class.getResourceAsStream("/dsh-web/" + name)) {
            if (stream == null) throw new IOException("Missing dsh-web asset " + name);
            send(ex, 200, type, stream.readAllBytes());
        }
    }

    private static void error(HttpExchange ex, int status, String message) throws IOException {
        json(ex, status, MAPPER.createObjectNode().put("error", message));
    }

    private static void json(HttpExchange ex, int status, JsonNode value) throws IOException {
        send(ex, status, "application/json", MAPPER.writeValueAsBytes(value));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    // Keep model interruption separate from the HTTP writer so cancellation can deliver a terminal event.
    private final class Turn implements Runnable {
        final String id;
        final String prompt;
        final String model;
        final ArrayBlockingQueue<ObjectNode> events = new ArrayBlockingQueue<>(64);
        final Thread worker = Thread.ofVirtual().unstarted(this);
        volatile boolean cancelled;

        Turn(String id, String prompt, String model) {
            this.id = id;
            this.prompt = prompt;
            this.model = model;
        }

        void cancel() {
            cancelled = true;
            worker.interrupt();
        }

        void emit(ObjectNode event) {
            try {
                if (cancelled) throw new CancellationException();
                events.put(event);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            }
        }

        @Override
        public void run() {
            try {
                if (cancelled) return;
                String result = model == null ? harness.run(id, cwd, prompt, this::emit)
                        : harness.run(id, cwd, prompt, this::emit,
                        new Harness.TurnOptions(model, harness.effort(), null, null, null));
                emit(MAPPER.createObjectNode().put("type", "done").put("text", result));
            } catch (Exception failure) {
                if (cancelled || Thread.currentThread().isInterrupted()) return;
                emit(MAPPER.createObjectNode().put("type", "error").put("message", "请求失败，请检查模型配置和会话状态。"));
            } finally {
                running.remove(id, this);
            }
        }
    }

    private void stream(HttpExchange ex, Turn turn) throws Exception {
        if (running.putIfAbsent(turn.id, turn) != null) {
            error(ex, 409, "当前会话正在生成回复。");
            return;
        }
        try {
            ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
            ex.sendResponseHeaders(200, 0);
            OutputStream out = ex.getResponseBody();
            turn.worker.start();
            while (true) {
                var event = turn.events.poll(1, TimeUnit.SECONDS);
                if (event == null && !turn.worker.isAlive() && turn.events.isEmpty()) {
                    event = MAPPER.createObjectNode().put("type", turn.cancelled ? "cancelled" : "error");
                }
                // Empty lines are keep-alives. A disconnected client interrupts a pending model call.
                if (event != null) out.write(MAPPER.writeValueAsBytes(event));
                out.write('\n');
                out.flush();
                if (event != null && switch (event.path("type").asText()) {
                    case "done", "error", "cancelled" -> true;
                    default -> false;
                }) return;
            }
        } finally {
            if (turn.worker.getState() == Thread.State.NEW) running.remove(turn.id, turn);
            else if (turn.worker.isAlive()) turn.cancel();
        }
    }

    @Override
    public synchronized void close() {
        if (server != null) server.stop(0);
        running.values().forEach(Turn::cancel);
        requests.shutdownNow();
    }
}
