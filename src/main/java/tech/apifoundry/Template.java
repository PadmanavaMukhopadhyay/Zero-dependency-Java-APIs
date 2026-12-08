package tech.apifoundry;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Abstract base class every API extends. It owns the per-API secret, the exact-path route table,
 * the admission permits for each lane, and the one place where a response is written. Subclasses register
 * their routes in their own constructor, after {@code super(...)}; there are no hooks called from this constructor.
 */
public abstract class Template {

    static final String JSON_TYPE = "application/json; charset=utf-8";
    private static final String SECRET_HEADER = "X-RapidAPI-Proxy-Secret";
    private static final Duration FAST_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration HEAVY_TIMEOUT = Duration.ofSeconds(10);

    /** Static configuration of one API. {@code toString()} never prints the secret. */
    public record Config(String name, String version, Set<String> hosts, String secret,
                         int maxBodyBytes, int fastPermits, int heavyPermits) {
        @Override
        public String toString() {
            return "Config[name=" + name + ", version=" + version + ", hosts=" + hosts + ", secret=[redacted], maxBodyBytes="
                    + maxBodyBytes + ", fastPermits=" + fastPermits + ", heavyPermits=" + heavyPermits + "]";
        }
    }

    /** LIGHT runs on the request's virtual thread; FAST and HEAVY run on their own bounded platform-thread pools. */
    public enum Lane { LIGHT, FAST, HEAVY }

    /** A route implementation. It returns a {@link Reply} and never touches the exchange. */
    @FunctionalInterface
    public interface Handler { Reply handle(Ctx c) throws Exception; }

    /** The response a handler returns; only the request thread writes it. */
    public record Reply(int status, String contentType, byte[] body, Map<String, String> headers) {
        static Reply json(int status, Object value) {
            return new Reply(status, JSON_TYPE, Json.write(value).getBytes(StandardCharsets.UTF_8), Map.of());
        }

        static Reply bytes(String contentType, byte[] body) {
            return new Reply(200, contentType, body, Map.of());
        }

        Reply with(String header, String value) {
            Map<String, String> h = new LinkedHashMap<>(headers);
            h.put(header, value);
            return new Reply(status, contentType, body, Collections.unmodifiableMap(h));
        }
    }

    /** What a handler sees of the request. */
    public record Ctx(String method, String path, Map<String, String> query, byte[] body, String requestId) {
        boolean isPost() { return "POST".equals(method); }

        /** Text input: the POST body when present, else the named query parameter, else 400. */
        String text(String param) {
            if (isPost() && body.length > 0) return new String(body, StandardCharsets.UTF_8);
            String t = query.get(param);
            if (t == null) throw new IllegalArgumentException("Parameter '" + param + "' is required (or send it as the POST body).");
            return t;
        }

        int intParam(String name, int def, int min, int max) {
            String s = query.get(name);
            if (s == null || s.isBlank()) return def;
            int v;
            try { v = Integer.parseInt(s.trim()); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Parameter '" + name + "' must be an integer."); }
            if (v < min || v > max) throw new IllegalArgumentException("Parameter '" + name + "' must be between " + min + " and " + max + ".");
            return v;
        }

        boolean boolParam(String name, boolean def) {
            String s = query.get(name);
            if (s == null || s.isBlank()) return def;
            return switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "true", "1", "yes", "on" -> true;
                case "false", "0", "no", "off" -> false;
                default -> throw new IllegalArgumentException("Parameter '" + name + "' must be true or false.");
            };
        }

        /** A 6-digit hex colour with an optional '#'; {@code def} is used when the parameter is absent or blank. */
        int color(String name, String def) {
            String s = query.get(name);
            if (s == null || s.isBlank()) s = def;
            String hex = s.trim();
            if (hex.startsWith("#")) hex = hex.substring(1);
            if (!hex.matches("[0-9a-fA-F]{6}")) throw new IllegalArgumentException("Parameter '" + name + "' must be a 6-digit hex color, e.g. 1a2b3c.");
            return Integer.parseInt(hex, 16);
        }
    }

    /** An error with an HTTP status. The message is sent to the client, so it must be client-safe. */
    public static final class ApiError extends RuntimeException {
        final int status;

        public ApiError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private record Route(Set<String> methods, String allow, String allowText, Lane lane, Duration timeout, Handler handler) {}

    private final Config cfg;
    private final Secret secret;
    private final Map<String, Route> routes = new HashMap<>();
    private final Semaphore fastPermits;
    private final Semaphore heavyPermits;
    private volatile Server.Shared shared;

    protected Template(Config cfg) {
        this.cfg = Objects.requireNonNull(cfg, "cfg");
        this.secret = Secret.of(cfg.secret());
        this.fastPermits = new Semaphore(Math.max(0, cfg.fastPermits()));
        this.heavyPermits = new Semaphore(Math.max(0, cfg.heavyPermits()));
    }

    protected final void get(String path, Lane lane, Handler h) { route(Set.of("GET"), path, lane, null, h); }

    protected final void post(String path, Lane lane, Handler h) { route(Set.of("POST"), path, lane, null, h); }

    /** Registers an exact-path route; {@code timeout} null means the lane default (FAST 2 s, HEAVY 10 s). */
    protected final void route(Set<String> methods, String path, Lane lane, Duration timeout, Handler h) {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(lane, "lane");
        Objects.requireNonNull(h, "handler");
        if (!path.startsWith("/") || path.equals("/health")) throw new IllegalArgumentException("Invalid route path: " + path);
        if (methods == null || methods.isEmpty()) throw new IllegalArgumentException("Route " + path + " needs at least one method");
        if (lane != Lane.LIGHT && permits(lane).availablePermits() == 0) {
            throw new IllegalStateException(cfg.name() + " has no " + lane + " permits for route " + path);
        }
        TreeSet<String> m = new TreeSet<>();
        for (String s : methods) m.add(s.toUpperCase(Locale.ROOT));
        Duration t = timeout != null ? timeout : lane == Lane.FAST ? FAST_TIMEOUT : lane == Lane.HEAVY ? HEAVY_TIMEOUT : null;
        Route r = new Route(Set.copyOf(m), String.join(", ", m), String.join(" or ", m), lane, t, h);
        if (routes.putIfAbsent(path, r) != null) throw new IllegalStateException("Duplicate route " + path + " in " + cfg.name());
    }

    /** Optional extra fields for this API's {@code GET /health}. */
    protected Map<String, Object> healthExtra() { return Map.of(); }

    /** Interrupt check for long loops: throws {@link CancellationException} once the request has timed out. */
    public static void checkpoint() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("request cancelled");
    }

    Config config() { return cfg; }

    boolean secretConfigured() { return secret != null; }

    void bind(Server.Shared shared) { this.shared = shared; }

    private Semaphore permits(Lane lane) {
        return switch (lane) {
            case FAST -> fastPermits;
            case HEAVY -> heavyPermits;
            case LIGHT -> throw new IllegalArgumentException("LIGHT routes take no permit");
        };
    }

    // ------------------------------------------------------------------ The request path

    private static final class Trace {
        String route = "-";
        Lane lane = Lane.LIGHT;
        long in;
    }

    /** The ten steps of the request path. Final, so no API can reorder them. Always closes the exchange. */
    final void handle(HttpExchange ex) {
        long start = System.nanoTime();
        String rid = newRequestId();
        Trace tr = new Trace();
        Reply reply;
        try {
            reply = process(ex, rid, tr);
        } catch (ApiError e) {
            reply = error(e.status, e.getMessage());
        } catch (IllegalArgumentException e) {
            reply = error(400, e.getMessage() == null ? "Bad Request" : e.getMessage());
        } catch (Throwable e) {
            System.err.println(Instant.now() + " ERROR req=" + rid + " api=" + cfg.name() + " route=" + tr.route + ": " + e);
            e.printStackTrace();
            reply = error(500, "Internal Server Error");
        }
        long out = send(ex, reply, rid);
        long ms = (System.nanoTime() - start) / 1_000_000;
        Server.Shared s = shared;
        if (s != null) s.metrics.request(cfg.name(), reply.status(), ms);
        logLine(rid, cfg.name(), tr.route, reply.status(), ms, tr.in, out, tr.lane);
    }

    private Reply process(HttpExchange ex, String rid, Trace tr) throws Exception {
        String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
        String path = ex.getRequestURI().getPath();

        // 1. GET /health: no auth, no lane
        if ("/health".equals(path)) {
            tr.route = "/health";
            if (!method.equals("GET")) return error(405, "Method Not Allowed. Use GET.").with("Allow", "GET");
            Map<String, Object> body = Json.obj("status", "UP", "api", cfg.name(), "version", cfg.version());
            body.putAll(healthExtra());
            return Reply.json(200, body);
        }
        Server.Metrics metrics = shared.metrics;

        // 2. secret: 503 when not configured, 403 when wrong or missing
        if (secret == null) return error(503, "service not configured");
        if (!secret.matches(ex.getRequestHeaders().getFirst(SECRET_HEADER))) {
            metrics.authFailure(cfg.name());
            return error(403, "Forbidden: Invalid or missing proxy secret.");
        }

        // 3. exact route lookup
        Route r = routes.get(path);
        if (r == null) return error(404, "Not Found");
        tr.route = path;
        tr.lane = r.lane();
        if (!r.methods().contains(method)) {
            return error(405, "Method Not Allowed. Use " + r.allowText() + ".").with("Allow", r.allow());
        }

        if (r.lane() == Lane.LIGHT) return r.handler().handle(context(ex, method, path, rid, tr, metrics));

        // 4. permit first, then the body
        Semaphore sem = permits(r.lane());
        if (!sem.tryAcquire()) {
            metrics.rejected(cfg.name(), "busy");
            return busy();
        }
        Permit permit = new Permit(sem);
        boolean handedOff = false;
        try {
            // 5 + 6. body and context
            Ctx c = context(ex, method, path, rid, tr, metrics);
            // 7. run on the lane, wait with the route's timeout
            Server.Pool pool = shared.pool(r.lane());
            Job job = new Job(r.handler(), c, permit);
            try {
                pool.execute(job);
            } catch (RejectedExecutionException e) {
                metrics.rejected(cfg.name(), "busy");
                return busy();
            }
            handedOff = true;   // from here on the job (or abandon()) releases the permit
            return job.await(r.timeout(), pool, metrics, cfg.name());
        } finally {
            if (!handedOff) permit.release();
        }
    }

    private Ctx context(HttpExchange ex, String method, String path, String rid, Trace tr, Server.Metrics metrics) {
        byte[] body = method.equals("POST") ? readBody(ex, metrics) : new byte[0];
        tr.in = body.length;
        return new Ctx(method, path, parseQuery(ex.getRequestURI().getRawQuery()), body, rid);
    }

    private byte[] readBody(HttpExchange ex, Server.Metrics metrics) {
        int max = cfg.maxBodyBytes();
        String cl = ex.getRequestHeaders().getFirst("Content-Length");
        long declared = -1;
        if (cl != null) {
            try { declared = Long.parseLong(cl.trim()); }
            catch (NumberFormatException e) { declared = -1; }
        }
        if (declared > max) {   // reply 413 without reading the body
            metrics.rejected(cfg.name(), "too_large");
            throw tooLarge(max);
        }
        byte[] data;
        try (InputStream in = ex.getRequestBody()) {
            data = in.readNBytes(max + 1);
        } catch (IOException e) {
            throw new ApiError(400, "Could not read the request body.");
        }
        if (data.length > max) {
            metrics.rejected(cfg.name(), "too_large");
            throw tooLarge(max);
        }
        return data;
    }

    private static ApiError tooLarge(int max) {
        return new ApiError(413, "Request body exceeds " + (max >= 1 << 20 ? (max >> 20) + " MB." : (max >> 10) + " KB."));
    }

    /** UTF-8 percent-decoding; the first value of a repeated parameter wins. */
    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isBlank()) return out;
        for (String param : raw.split("&")) {
            String[] kv = param.split("=", 2);
            try {
                out.putIfAbsent(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length == 2 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Malformed URL encoding in query string.");
            }
        }
        return out;
    }

    static Reply error(int status, String message) {
        return Reply.json(status, Json.obj("error", message, "status", status));
    }

    private static Reply busy() {
        return error(503, "server busy, retry shortly").with("Retry-After", "1");
    }

    static String newRequestId() {
        return HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    }

    /** Writes a reply once, with the standard headers, and closes the exchange. Returns the body bytes written. */
    static long send(HttpExchange ex, Reply r, String rid) {
        try {
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", r.contentType());
            for (Map.Entry<String, String> e : r.headers().entrySet()) h.set(e.getKey(), e.getValue());
            h.set("X-Request-Id", rid);
            h.set("X-Content-Type-Options", "nosniff");
            h.set("Cache-Control", "no-store");
            byte[] b = r.body();
            if (b.length == 0 || "HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(r.status(), -1);
                return 0;
            }
            ex.sendResponseHeaders(r.status(), b.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(b);
            }
            return b.length;
        } catch (IOException e) {
            return 0;   // client went away
        } finally {
            ex.close();
        }
    }

    /** For requests no API owns (missing or unknown Host): answer, count and log them like any other. */
    static void unrouted(HttpExchange ex, int status, String message, Server.Metrics metrics) {
        long start = System.nanoTime();
        String rid = newRequestId();
        long out = send(ex, error(status, message), rid);
        long ms = (System.nanoTime() - start) / 1_000_000;
        if (metrics != null) metrics.request("none", status, ms);
        logLine(rid, "none", "-", status, ms, 0, out, Lane.LIGHT);
    }

    /** One line per request. Never the query string, body or headers (they carry user data and the secret). */
    private static void logLine(String rid, String api, String route, int status, long ms, long in, long out, Lane lane) {
        System.out.println(Instant.now() + " req=" + rid + " api=" + api + " route=" + route + " status=" + status
                + " ms=" + ms + " in=" + in + " out=" + out + " lane=" + lane);
    }

    // ------------------------------------------------------------------ Lane hand-off

    /** A permit that is released exactly once, by whichever side ends up owning it. */
    private static final class Permit {
        private final Semaphore sem;
        private final AtomicBoolean released = new AtomicBoolean();

        Permit(Semaphore sem) { this.sem = sem; }

        void release() { if (released.compareAndSet(false, true)) sem.release(); }
    }

    /**
     * One handler run on a lane. A job that has started keeps its permit until it really stops; a job abandoned
     * while still queued is removed from the queue and its permit is released by the request thread.
     */
    private static final class Job implements Runnable {
        private static final int QUEUED = 0, RUNNING = 1, ABANDONED = 2;

        private final Handler handler;
        private final Ctx ctx;
        private final Permit permit;
        private final AtomicInteger state = new AtomicInteger(QUEUED);
        private final CompletableFuture<Reply> result = new CompletableFuture<>();
        private Thread runner;        // guarded by this
        private boolean cancelled;    // guarded by this

        Job(Handler handler, Ctx ctx, Permit permit) {
            this.handler = handler;
            this.ctx = ctx;
            this.permit = permit;
        }

        @Override
        public void run() {
            if (!state.compareAndSet(QUEUED, RUNNING)) return;   // abandoned while queued
            synchronized (this) {
                runner = Thread.currentThread();
                if (cancelled) runner.interrupt();
            }
            try {
                result.complete(handler.handle(ctx));
            } catch (Throwable t) {
                result.completeExceptionally(t);
            } finally {
                synchronized (this) {
                    runner = null;
                }
                Thread.interrupted();   // never hand a lane thread back with the interrupt flag set
                permit.release();
            }
        }

        Reply await(Duration timeout, Server.Pool pool, Server.Metrics metrics, String api) throws Exception {
            try {
                return result.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                abandon(pool);
                metrics.rejected(api, "timeout");
                return error(503, "request timed out").with("Retry-After", "1");
            } catch (InterruptedException e) {
                abandon(pool);
                Thread.currentThread().interrupt();
                return error(503, "server shutting down").with("Retry-After", "1");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof Exception failure) throw failure;
                if (cause instanceof Error fatal) throw fatal;
                throw e;
            }
        }

        private void abandon(Server.Pool pool) {
            if (state.compareAndSet(QUEUED, ABANDONED)) {
                pool.remove(this);
                permit.release();
            } else {
                synchronized (this) {
                    cancelled = true;
                    if (runner != null) runner.interrupt();
                }
            }
        }
    }

    // ------------------------------------------------------------------ Secret

    /** SHA-256 digest of the configured secret, compared in constant time; length differences leak nothing. */
    private static final class Secret {
        private final byte[] digest;

        private Secret(byte[] digest) { this.digest = digest; }

        static Secret of(String s) { return s == null || s.isBlank() ? null : new Secret(sha256(s)); }

        boolean matches(String header) { return header != null && MessageDigest.isEqual(digest, sha256(header)); }

        private static byte[] sha256(String s) {
            try {
                return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is not available", e);
            }
        }

        @Override
        public String toString() { return "[redacted]"; }
    }

    // ------------------------------------------------------------------ JSON

    /**
     * The one JSON implementation. The parser is the batch parser (strict RFC 8259, numbers keep their text) with the
     * nesting limit lowered to 64 and duplicate keys resolved as "last one wins".
     */
    public static final class Json {
        public record Num(String raw) {}

        /** A pre-serialised JSON fragment, written as-is. */
        public record Raw(String json) {}

        static final Object NULL = new Object();

        public static final class JsonError extends Exception {
            final int pos;

            JsonError(String message, int pos) {
                super(message);
                this.pos = pos;
            }
        }

        private static final int MAX_DEPTH = 64;

        private final String s;
        private int i;

        private Json(String s) { this.s = s; }

        static Object parse(String s) throws JsonError {
            Json p = new Json(s);
            p.ws();
            Object v = p.value(0);
            p.ws();
            if (p.i < s.length()) throw new JsonError("Unexpected trailing content", p.i);
            return v;
        }

        private void ws() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++; else break;
            }
        }

        private Object value(int depth) throws JsonError {
            if (depth > MAX_DEPTH) throw new JsonError("Nesting deeper than " + MAX_DEPTH, i);
            if (i >= s.length()) throw new JsonError("Unexpected end of input", i);
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", NULL);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) yield number();
                    throw new JsonError("Unexpected character '" + c + "'", i);
                }
            };
        }

        private Object literal(String word, Object v) throws JsonError {
            if (!s.startsWith(word, i)) throw new JsonError("Invalid literal (expected " + word + ")", i);
            i += word.length();
            return v;
        }

        private Map<String, Object> object(int depth) throws JsonError {
            Map<String, Object> m = new LinkedHashMap<>();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') throw new JsonError("Expected a string key", i);
                String k = string();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw new JsonError("Expected ':' after key", i);
                i++;
                ws();
                m.put(k, value(depth + 1));   // a duplicate key replaces the earlier value: last one wins
                ws();
                if (i >= s.length()) throw new JsonError("Unterminated object", i);
                char c = s.charAt(i++);
                if (c == '}') return m;
                if (c != ',') throw new JsonError("Expected ',' or '}' in object", i - 1);
            }
        }

        private List<Object> array(int depth) throws JsonError {
            List<Object> a = new ArrayList<>();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return a; }
            while (true) {
                ws();
                a.add(value(depth + 1));
                ws();
                if (i >= s.length()) throw new JsonError("Unterminated array", i);
                char c = s.charAt(i++);
                if (c == ']') return a;
                if (c != ',') throw new JsonError("Expected ',' or ']' in array", i - 1);
            }
        }

        private String string() throws JsonError {
            int start = i;
            i++;
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (i >= s.length()) throw new JsonError("Unterminated string", start);
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c < 0x20) throw new JsonError("Unescaped control character in string", i - 1);
                if (c != '\\') { sb.append(c); continue; }
                if (i >= s.length()) throw new JsonError("Unterminated escape", i);
                char e = s.charAt(i++);
                switch (e) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) throw new JsonError("Truncated \\u escape", i);
                        try { sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); }
                        catch (NumberFormatException ex) { throw new JsonError("Invalid \\u escape", i); }
                        i += 4;
                    }
                    default -> throw new JsonError("Invalid escape '\\" + e + "'", i - 1);
                }
            }
        }

        private Num number() throws JsonError {
            int start = i;
            if (s.charAt(i) == '-') i++;
            if (i >= s.length()) throw new JsonError("Invalid number", start);
            if (s.charAt(i) == '0') {
                i++;
                if (i < s.length() && Character.isDigit(s.charAt(i))) throw new JsonError("Leading zeros are not allowed", start);
            } else if (Character.isDigit(s.charAt(i))) {
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            } else throw new JsonError("Invalid number", start);
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                if (i >= s.length() || !Character.isDigit(s.charAt(i))) throw new JsonError("Digit expected after decimal point", i);
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                if (i >= s.length() || !Character.isDigit(s.charAt(i))) throw new JsonError("Digit expected in exponent", i);
                while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
            }
            return new Num(s.substring(start, i));
        }

        /** Writes Map, Collection, String, Number, Boolean, null / NULL, Num and Raw; anything else as its string. */
        static String write(Object v) {
            StringBuilder sb = new StringBuilder(256);
            write(sb, v);
            return sb.toString();
        }

        private static void write(StringBuilder sb, Object v) {
            if (v == null || v == NULL) sb.append("null");
            else if (v instanceof String str) sb.append('"').append(escape(str)).append('"');
            else if (v instanceof Raw r) sb.append(r.json());
            else if (v instanceof Num n) sb.append(n.raw());
            else if (v instanceof Double || v instanceof Float) {
                double d = ((Number) v).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) sb.append("null");
                else if (d == Math.rint(d) && Math.abs(d) < 1e15) sb.append((long) d);
                else sb.append(d);
            } else if (v instanceof Number || v instanceof Boolean) sb.append(v);
            else if (v instanceof Map<?, ?> m) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append('"').append(escape(String.valueOf(e.getKey()))).append("\":");
                    write(sb, e.getValue());
                }
                sb.append('}');
            } else if (v instanceof Collection<?> c) {
                sb.append('[');
                boolean first = true;
                for (Object o : c) {
                    if (!first) sb.append(',');
                    first = false;
                    write(sb, o);
                }
                sb.append(']');
            } else sb.append('"').append(escape(v.toString())).append('"');
        }

        /** Insertion-ordered, mutable map from alternating key/value pairs (values may be null). */
        static Map<String, Object> obj(Object... kv) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (int k = 0; k < kv.length; k += 2) m.put((String) kv[k], kv[k + 1]);
            return m;
        }

        static String escape(String s) {
            if (s == null) return "";
            StringBuilder sb = new StringBuilder(s.length() + 16);
            for (int k = 0; k < s.length(); k++) {
                char c = s.charAt(k);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    default -> {
                        if (c < 0x20 || c == 0x2028 || c == 0x2029) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        else sb.append(c);
                    }
                }
            }
            return sb.toString();
        }
    }
}
