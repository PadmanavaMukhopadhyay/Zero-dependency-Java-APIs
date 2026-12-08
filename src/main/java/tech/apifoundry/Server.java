package tech.apifoundry;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;

/**
 * One public {@link HttpServer} (virtual thread per request) routing by Host to the APIs, the two lanes, the admin
 * server with {@code /metrics} and {@code /health}, and shutdown.
 */
public final class Server {

    private static final int BACKLOG = 1024;
    private static final int LANE_QUEUE = 8;

    private final Function<String, String> env;
    private final List<Template> apis = new ArrayList<>();
    private final Map<String, Template> byHost = new HashMap<>();
    private final List<HttpServer> publicServers = new ArrayList<>();
    private HttpServer adminServer;
    private ExecutorService requestThreads;
    private Shared shared;
    private boolean stopped;

    /** {@code env} is the environment lookup (injected, not read directly, so it is easy to override). */
    public Server(Function<String, String> env) {
        this.env = env;
    }

    /** Adds an API. A hostname already taken (after normalisation) is an {@link IllegalStateException}. */
    public synchronized Server add(Template api) {
        if (shared != null) throw new IllegalStateException("Server already started");
        String name = api.config().name();
        for (Template t : apis) {
            if (t.config().name().equals(name)) throw new IllegalStateException("Duplicate API name: " + name);
        }
        Set<String> mine = new HashSet<>();
        for (String h : api.config().hosts()) {
            String key = HostRouter.normalise(h);
            if (key.isEmpty() || byHost.containsKey(key) || !mine.add(key)) {
                throw new IllegalStateException("Duplicate or empty hostname '" + h + "' for API " + name);
            }
        }
        for (String key : mine) byHost.put(key, api);
        apis.add(api);
        return this;
    }

    /** Starts everything and returns the bound public port (configure port 0 to let the OS pick one). */
    public synchronized int start() throws IOException {
        if (shared != null) throw new IllegalStateException("Server already started");
        if (apis.isEmpty()) throw new IllegalStateException("No APIs added");
        int cores = Runtime.getRuntime().availableProcessors();
        int port = intEnv("APIFOUNDRY_PORT", 8080, 0, 65535);
        int adminPort = intEnv("APIFOUNDRY_ADMIN_PORT", 9090, 0, 65535);
        int fastThreads = intEnv("APIFOUNDRY_FAST_THREADS", Math.max(1, cores / 2), 1, 1024);
        int heavyThreads = intEnv("APIFOUNDRY_HEAVY_THREADS", cores, 1, 1024);
        String topology = envOr("APIFOUNDRY_TOPOLOGY", "router").trim().toLowerCase(Locale.ROOT);
        if (!topology.equals("router") && !topology.equals("ports")) {
            throw new IllegalArgumentException("APIFOUNDRY_TOPOLOGY must be router or ports, got '" + topology + "'.");
        }

        Metrics metrics = new Metrics();
        Shared s = new Shared(new Pool("fast", fastThreads, LANE_QUEUE), new Pool("heavy", heavyThreads, LANE_QUEUE), metrics);
        requestThreads = Executors.newVirtualThreadPerTaskExecutor();
        int bound;
        try {
            if (topology.equals("router")) {
                HttpServer http = HttpServer.create(new InetSocketAddress(port), BACKLOG);
                http.createContext("/", new HostRouter(Map.copyOf(byHost), metrics));
                publicServers.add(http);
                bound = http.getAddress().getPort();
            } else {
                // benchmark variant V2: one server per API on port+1, port+2, ... with no Host check
                for (int i = 0; i < apis.size(); i++) {
                    HttpServer http = HttpServer.create(new InetSocketAddress(port == 0 ? 0 : port + i + 1), BACKLOG);
                    http.createContext("/", apis.get(i)::handle);
                    publicServers.add(http);
                }
                bound = port == 0 ? publicServers.get(0).getAddress().getPort() : port;
            }
            adminServer = HttpServer.create(new InetSocketAddress(adminPort), 64);
            adminServer.createContext("/", new AdminHandler(s, apiNames()));
        } catch (IOException | RuntimeException e) {
            for (HttpServer http : publicServers) http.stop(0);
            publicServers.clear();
            if (adminServer != null) adminServer.stop(0);
            adminServer = null;
            s.fast.shutdownNow();
            s.heavy.shutdownNow();
            requestThreads.shutdownNow();
            throw e;
        }
        shared = s;
        for (Template t : apis) t.bind(s);
        for (HttpServer http : publicServers) {
            http.setExecutor(requestThreads);
            http.start();
        }
        adminServer.setExecutor(requestThreads);
        adminServer.start();
        if (topology.equals("ports")) {
            for (int i = 0; i < apis.size(); i++) {
                System.out.println("ports topology: " + apis.get(i).config().name() + " on :" + publicServers.get(i).getAddress().getPort());
            }
        }
        return bound;
    }

    /** Public servers stop(5) in parallel, then the lanes get 3 s to finish before they are interrupted. */
    public void stop() {
        Shared s;
        synchronized (this) {
            if (stopped || shared == null) return;
            stopped = true;
            s = shared;
        }
        List<Thread> stoppers = new ArrayList<>();
        for (HttpServer http : publicServers) stoppers.add(Thread.ofPlatform().name("stop-http").start(() -> http.stop(5)));
        for (Thread t : stoppers) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (adminServer != null) adminServer.stop(0);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        s.fast.shutdown();
        s.heavy.shutdown();
        try {
            s.fast.awaitUntil(deadline);
            s.heavy.awaitUntil(deadline);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        s.fast.shutdownNow();
        s.heavy.shutdownNow();
        requestThreads.shutdown();
    }

    private List<String> apiNames() {
        List<String> names = new ArrayList<>();
        for (Template t : apis) names.add(t.config().name());
        return List.copyOf(names);
    }

    private String envOr(String key, String def) {
        String v = env.apply(key);
        return v == null || v.isBlank() ? def : v;
    }

    private int intEnv(String key, int def, int min, int max) {
        String v = env.apply(key);
        if (v == null || v.isBlank()) return def;
        int n;
        try {
            n = Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            n = Integer.MIN_VALUE;
        }
        if (n < min || n > max) throw new IllegalArgumentException(key + " must be an integer between " + min + " and " + max + ", got '" + v + "'.");
        return n;
    }

    // ------------------------------------------------------------------ Lanes

    /** One lane: a bounded pool of platform threads plus a bounded queue. The OS time-slices the threads. */
    static final class Pool {
        final String lane;
        private final ThreadPoolExecutor executor;

        Pool(String lane, int threads, int queue) {
            this.lane = lane;
            AtomicInteger n = new AtomicInteger();
            this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queue),
                    r -> {
                        Thread t = new Thread(r, "lane-" + lane + "-" + n.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy());
        }

        void execute(Runnable task) { executor.execute(task); }

        boolean remove(Runnable task) { return executor.remove(task); }

        int active() { return executor.getActiveCount(); }

        int queued() { return executor.getQueue().size(); }

        void shutdown() { executor.shutdown(); }

        void shutdownNow() { executor.shutdownNow(); }

        void awaitUntil(long deadlineNanos) throws InterruptedException {
            long left = deadlineNanos - System.nanoTime();
            if (left > 0) executor.awaitTermination(left, TimeUnit.NANOSECONDS);
        }
    }

    /** What every Template is bound to: the lane pools and the metrics. */
    static final class Shared {
        final Pool fast;
        final Pool heavy;
        final Metrics metrics;

        Shared(Pool fast, Pool heavy, Metrics metrics) {
            this.fast = fast;
            this.heavy = heavy;
            this.metrics = metrics;
        }

        Pool pool(Template.Lane lane) {
            return switch (lane) {
                case FAST -> fast;
                case HEAVY -> heavy;
                case LIGHT -> throw new IllegalArgumentException("LIGHT has no pool");
            };
        }
    }

    // ------------------------------------------------------------------ Host routing

    static final class HostRouter implements HttpHandler {
        private final Map<String, Template> hosts;
        private final Metrics metrics;

        HostRouter(Map<String, Template> hosts, Metrics metrics) {
            this.hosts = hosts;
            this.metrics = metrics;
        }

        @Override
        public void handle(HttpExchange ex) {
            String host = ex.getRequestHeaders().getFirst("Host");   // X-Forwarded-Host is ignored on purpose
            if (host == null || host.isBlank()) {
                Template.unrouted(ex, 400, "Missing Host header", metrics);
                return;
            }
            Template t = hosts.get(normalise(host));
            if (t == null) {
                Template.unrouted(ex, 404, "Unknown host", metrics);
                return;
            }
            t.handle(ex);
        }

        /** Lower-case, strip ":port", strip one trailing dot: {@code QR.example.com.:8080} becomes {@code qr.example.com}. */
        static String normalise(String raw) {
            String s = raw.trim().toLowerCase(Locale.ROOT);
            if (s.startsWith("[")) {
                int close = s.indexOf(']');
                if (close > 0) s = s.substring(0, close + 1);
            } else {
                int colon = s.lastIndexOf(':');
                if (colon >= 0) s = s.substring(0, colon);
            }
            if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
            return s;
        }
    }

    // ------------------------------------------------------------------ Admin server (:9090, never routed)

    static final class AdminHandler implements HttpHandler {
        private final Shared shared;
        private final List<String> apiNames;

        AdminHandler(Shared shared, List<String> apiNames) {
            this.shared = shared;
            this.apiNames = apiNames;
        }

        @Override
        public void handle(HttpExchange ex) {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
            Template.Reply r;
            if (!"/metrics".equals(path) && !"/health".equals(path)) r = Template.error(404, "Not Found");
            else if (!method.equals("GET")) r = Template.error(405, "Method Not Allowed. Use GET.").with("Allow", "GET");
            else if (path.equals("/health")) r = Template.Reply.json(200, Template.Json.obj("status", "UP", "apis", apiNames));
            else r = new Template.Reply(200, "text/plain; version=0.0.4; charset=utf-8",
                        shared.metrics.render(shared).getBytes(StandardCharsets.UTF_8), Map.of());
            Template.send(ex, r, Template.newRequestId());
        }
    }

    // ------------------------------------------------------------------ Metrics (Prometheus text, written by hand)

    static final class Metrics {
        private final long startNanos = System.nanoTime();
        private final Map<String, LongAdder> requests = new ConcurrentHashMap<>();
        private final Map<String, LongAdder> rejections = new ConcurrentHashMap<>();
        private final Map<String, LongAdder> authFailures = new ConcurrentHashMap<>();
        private final Map<String, LongAdder> msSum = new ConcurrentHashMap<>();
        private final Map<String, LongAdder> msCount = new ConcurrentHashMap<>();

        void request(String api, int status, long ms) {
            add(requests, "api=\"" + api + "\",status=\"" + status + "\"", 1);
            add(msSum, "api=\"" + api + "\"", ms);
            add(msCount, "api=\"" + api + "\"", 1);
        }

        /** reason: busy, timeout or too_large. */
        void rejected(String api, String reason) {
            add(rejections, "api=\"" + api + "\",reason=\"" + reason + "\"", 1);
        }

        void authFailure(String api) {
            add(authFailures, "api=\"" + api + "\"", 1);
        }

        private static void add(Map<String, LongAdder> m, String labels, long n) {
            m.computeIfAbsent(labels, k -> new LongAdder()).add(n);
        }

        String render(Shared s) {
            StringBuilder sb = new StringBuilder(2048);
            family(sb, "apifoundry_requests_total", "counter", "Requests answered, by API and HTTP status.", requests);
            family(sb, "apifoundry_rejected_total", "counter", "Requests refused with 503 or 413, by reason.", rejections);
            family(sb, "apifoundry_auth_failures_total", "counter", "Requests with a wrong or missing proxy secret.", authFailures);
            family(sb, "apifoundry_request_ms_sum", "counter", "Total request time in milliseconds.", msSum);
            family(sb, "apifoundry_request_count", "counter", "Requests timed, for the average with _ms_sum.", msCount);
            sb.append("# HELP apifoundry_lane_active Lane threads currently running a handler.\n");
            sb.append("# TYPE apifoundry_lane_active gauge\n");
            for (Pool p : List.of(s.fast, s.heavy)) sb.append("apifoundry_lane_active{lane=\"").append(p.lane).append("\"} ").append(p.active()).append('\n');
            sb.append("# HELP apifoundry_lane_queued Tasks waiting in the lane queue.\n");
            sb.append("# TYPE apifoundry_lane_queued gauge\n");
            for (Pool p : List.of(s.fast, s.heavy)) sb.append("apifoundry_lane_queued{lane=\"").append(p.lane).append("\"} ").append(p.queued()).append('\n');
            Runtime rt = Runtime.getRuntime();
            sb.append("# HELP apifoundry_heap_used_bytes Heap in use.\n");
            sb.append("# TYPE apifoundry_heap_used_bytes gauge\n");
            sb.append("apifoundry_heap_used_bytes ").append(rt.totalMemory() - rt.freeMemory()).append('\n');
            sb.append("# HELP apifoundry_uptime_seconds Seconds since start.\n");
            sb.append("# TYPE apifoundry_uptime_seconds gauge\n");
            sb.append("apifoundry_uptime_seconds ").append((System.nanoTime() - startNanos) / 1_000_000_000L).append('\n');
            return sb.toString();
        }

        private static void family(StringBuilder sb, String name, String type, String help, Map<String, LongAdder> m) {
            sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
            sb.append("# TYPE ").append(name).append(' ').append(type).append('\n');
            for (Map.Entry<String, LongAdder> e : new TreeMap<>(m).entrySet()) {
                sb.append(name).append('{').append(e.getKey()).append("} ").append(e.getValue().sum()).append('\n');
            }
        }
    }
}
