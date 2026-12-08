import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Closed-loop load test for the three apifoundry APIs (QR, XLSX, Fuzzy) behind one Host-routed port.
 * It measures how much each API takes before it answers 503, and whether a flood on the heavy APIs slows QR.
 * Run with {@code java LoadTest.java}; JDK standard library only. See README.md.
 */
public final class LoadTest {

    private static final String SECRET_HEADER = "X-RapidAPI-Proxy-Secret";
    private static final String JSON = "application/json";
    private static final String OCTET = "application/octet-stream";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration WARM_UP = Duration.ofSeconds(3);
    private static final Duration PAUSE = Duration.ofSeconds(2);
    private static final Duration FLOOD_RAMP = Duration.ofSeconds(1);
    private static final long SEED = 42L;
    private static final int MAX_ROWS = 50_000;   // the server's per-sheet row cap; more would be a 413, not load
    private static final int NO_ROW_CHECK = -1;
    private static final Pattern API_FIELD = Pattern.compile("\"api\"\\s*:\\s*\"([^\"]*)\"");
    private static final String HOST_ADVICE = "If the host names are right, the Host header was not sent: add "
            + "-Djdk.httpclient.allowRestrictedHeaders=host to the java command "
            + "(java -Djdk.httpclient.allowRestrictedHeaders=host LoadTest.java).";

    static final int EXIT_OK = 0;
    static final int EXIT_CONFIG = 1;
    static final int EXIT_SANITY = 2;
    static final int EXIT_CRASH = 3;

    private final Config cfg;
    private final Routes routes;
    private final Report report;
    private final List<RunResult> results = new ArrayList<>();
    private RunResult qrAlone;
    private RunResult qrFlooded;

    private LoadTest(Config cfg, Routes routes, Report report) {
        this.cfg = cfg;
        this.routes = routes;
        this.report = report;
    }

    public static void main(String[] args) {
        // Must come before any java.net.http class loads: the client reads this property once, and without it
        // it refuses to set the Host header that the server routes on.
        System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host");
        System.exit(run());
    }

    private static int run() {
        Config cfg;
        try {
            cfg = Config.fromEnv();
        } catch (ConfigException e) {
            System.err.println(e.getMessage());
            return EXIT_CONFIG;
        }
        Routes routes = Routes.build(cfg);
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        try (Report report = Report.open(cfg, start)) {
            return new LoadTest(cfg, routes, report).runGuarded(start);
        } catch (IOException e) {
            System.err.println("Cannot write results under OUT=" + cfg.out() + ": " + e.getMessage());
            return EXIT_CONFIG;
        }
    }

    /** A crash must not look like a finished run: it gets its own exit code, and the partial summary stays. */
    private int runGuarded(Instant start) {
        try {
            return execute(start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            report.line("=== ABORTED: interrupted");
            return EXIT_CRASH;
        } catch (RuntimeException e) {
            report.line("=== ABORTED: unexpected " + e.getClass().getName() + ": " + e.getMessage());
            e.printStackTrace();
            return EXIT_CRASH;
        }
    }

    private int execute(Instant start) throws InterruptedException {
        report.header(cfg, start);
        report.section("--- 0. Sanity");
        List<String> failures = sanity();
        if (!failures.isEmpty()) {
            report.section("=== RESULT NOTES");
            report.line("(1) sanity: FAILED, no load was sent:");
            failures.forEach(f -> report.line("    " + f));
            return EXIT_SANITY;
        }
        warmUp();
        runPhase("--- 1. QR", List.of(
                new Plan("1.1", routes.qr(), 2, Kind.CLEAN),
                new Plan("1.2", routes.qr(), 8, Kind.CLEAN),
                new Plan("1.3", routes.qr(), 50, Kind.OVER),
                new Plan("1.4", routes.qr(), 200, Kind.OVER),
                new Plan("1.5", routes.code128(), 8, Kind.CLEAN)));
        runPhase("--- 2. XLSX", List.of(
                new Plan("2.1", routes.convert(), 1, Kind.CLEAN),
                new Plan("2.2", routes.convert(), 3, Kind.CLEAN),
                new Plan("2.3", routes.convert(), 10, Kind.OVER),
                new Plan("2.4", routes.inspect(), 3, Kind.CLEAN)));
        runPhase("--- 3. Fuzzy", List.of(
                new Plan("3.1", routes.similarity(), 4, Kind.CLEAN),
                new Plan("3.2", routes.similarity(), 20, Kind.OVER),
                new Plan("3.3", routes.match(), 6, Kind.CLEAN),
                new Plan("3.4", routes.dedupe(), 6, Kind.CLEAN)));
        isolation();
        writeNotes();
        return EXIT_OK;
    }

    // ------------------------------------------------------------------ Phase 0: sanity

    private List<String> sanity() throws InterruptedException {
        List<String> failures = new ArrayList<>();
        try (HttpClient client = newClient()) {
            for (Api api : List.of(cfg.qr(), cfg.xlsx(), cfg.fuzzy())) checkHealth(client, api, failures);
            // Without working Host routing every route check would fail for the same reason: stop here.
            if (!failures.isEmpty()) return failures;
            for (Route route : routes.sanityRoutes()) checkRoute(client, route, failures);
        }
        return failures;
    }

    /** Proves the Host header really reached the server: only the right API answers with its own name. */
    private void checkHealth(HttpClient client, Api api, List<String> failures) throws InterruptedException {
        String what = "health " + api.host();
        HttpRequest request;
        try {
            request = Route.health(api).toRequest(cfg.target());
        } catch (IllegalArgumentException e) {
            fail(failures, what, "The JDK HTTP client refused to set the Host header. " + HOST_ADVICE);
            return;
        }
        long start = System.nanoTime();
        HttpResponse<byte[]> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            fail(failures, what, "no response from " + cfg.target() + " (" + describe(e) + ")");
            return;
        }
        double ms = millisSince(start);
        String seen = apiField(response.body());
        if (response.statusCode() == 200 && api.name().equals(seen)) {
            sanityLine(what, "200", "api=" + seen, ms);
            return;
        }
        fail(failures, what, "GET /health with Host " + api.host() + " gave HTTP " + response.statusCode()
                + (seen == null ? " without an \"api\" field" : " with api=" + seen)
                + ", expected api=" + api.name() + ". " + HOST_ADVICE);
    }

    private void checkRoute(HttpClient client, Route route, List<String> failures) throws InterruptedException {
        long start = System.nanoTime();
        HttpResponse<byte[]> response;
        try {
            response = client.send(route.toRequest(cfg.target()), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            fail(failures, route.name(), "no response (" + describe(e) + ")");
            return;
        }
        double ms = millisSince(start);
        int status = response.statusCode();
        String note = route.expectedRows() == NO_ROW_CHECK ? "" : "X-Row-Count=" + rowCount(response);
        sanityLine(route.name(), String.valueOf(status), note, ms);
        if (status != 200) {
            failures.add(route.name() + ": HTTP " + status + " " + excerpt(response.body()));
        } else if (route.expectedRows() != NO_ROW_CHECK && !rowCount(response).equals(String.valueOf(route.expectedRows()))) {
            // A wrong count means the generated workbook was misread, so every later XLSX number would be suspect.
            failures.add(route.name() + ": X-Row-Count=" + rowCount(response) + ", expected " + route.expectedRows());
        }
    }

    private void fail(List<String> failures, String what, String why) {
        sanityLine(what, "---", "FAILED", Double.NaN);
        failures.add(what + ": " + why);
    }

    private void sanityLine(String what, String status, String note, double ms) {
        report.line(String.format(Locale.ROOT, "  %-28s %3s  %-18s %8s ms", what, status, note, Report.fmt1(ms)));
    }

    private static String rowCount(HttpResponse<byte[]> response) {
        return response.headers().firstValue("X-Row-Count").orElse("missing");
    }

    private static String apiField(byte[] body) {
        Matcher m = API_FIELD.matcher(new String(body, StandardCharsets.UTF_8));
        return m.find() ? m.group(1) : null;
    }

    /** The server's error bodies are short JSON messages; they never echo the secret. */
    private static String excerpt(byte[] body) {
        String text = new String(body, StandardCharsets.UTF_8).replaceAll("\\s+", " ").strip();
        return text.length() <= 160 ? text : text.substring(0, 160) + "...";
    }

    private static String describe(IOException e) {
        return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
    }

    private static double millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1e6;
    }

    // ------------------------------------------------------------------ Phases 1-4

    /** JIT, connection pools and server caches warm up here, so the first measured run is not penalised. */
    private void warmUp() throws InterruptedException {
        progress("warm-up: " + WARM_UP.toSeconds() + " s at c=2 on each route (not reported)");
        for (Route route : routes.mainSeven()) measure(new Plan("warm-up", route, 2, Kind.CLEAN), WARM_UP);
    }

    private void runPhase(String heading, List<Plan> plans) throws InterruptedException {
        report.section(heading);
        report.columns();
        for (Plan plan : plans) record(runOne(plan));
    }

    /** The pause lets the previous run's queued work and connections drain before the next one starts. */
    private RunResult runOne(Plan plan) throws InterruptedException {
        Thread.sleep(PAUSE);
        progress(plan.label() + " " + plan.route().name() + " c=" + plan.c() + " " + plan.kind().text()
                + ", " + cfg.secs() + " s");
        return measure(plan, Duration.ofSeconds(cfg.secs()));
    }

    private RunResult measure(Plan plan, Duration length) throws InterruptedException {
        long deadline = System.nanoTime() + length.toNanos();
        Load load = Load.start(cfg.target(), plan.route(), plan.c(), () -> System.nanoTime() < deadline);
        return new RunResult(plan, load.await());
    }

    private void record(RunResult result) {
        results.add(result);
        report.run(result);
    }

    /** QR alone, then QR again while XLSX and Fuzzy are flooded; only the QR numbers are judged. */
    private void isolation() throws InterruptedException {
        report.section("--- 4. Isolation");
        report.columns();
        qrAlone = runOne(new Plan("4.1 alone", routes.qr(), 5, Kind.CLEAN));
        record(qrAlone);
        Thread.sleep(PAUSE);
        progress("4.2 floods /convert c=10 and /match c=10, then /qr c=5, " + cfg.secs() + " s");
        AtomicBoolean flooding = new AtomicBoolean(true);
        Load xlsxFlood = Load.start(cfg.target(), routes.convert(), 10, flooding::get);
        Load fuzzyFlood = Load.start(cfg.target(), routes.match(), 10, flooding::get);
        // Let the floods reach full pressure first, so no part of the QR run is measured on a quiet server.
        Thread.sleep(FLOOD_RAMP);
        qrFlooded = measure(new Plan("4.2 qr+flood", routes.qr(), 5, Kind.CLEAN), Duration.ofSeconds(cfg.secs()));
        flooding.set(false);
        record(qrFlooded);
        record(new RunResult(new Plan("4.2 flood", routes.convert(), 10, Kind.OVER), xlsxFlood.await()));
        record(new RunResult(new Plan("4.2 flood", routes.match(), 10, Kind.OVER), fuzzyFlood.await()));
    }

    // ------------------------------------------------------------------ Result notes

    private void writeNotes() {
        report.section("=== RESULT NOTES");
        report.line("(1) sanity: OK (3 /health checks named the right API; 8 requests returned 200; X-Row-Count matched)");
        cleanNote();
        overNote();
        isolationNote();
    }

    private void cleanNote() {
        List<String> bad = results.stream()
                .filter(r -> r.plan().kind() == Kind.CLEAN && r.stats().nonOk() > 0)
                .map(r -> "    " + r.title() + ": " + r.stats().problems(false))
                .toList();
        if (bad.isEmpty()) {
            report.line("(2) clean runs: every response was 200.");
            return;
        }
        report.line("(2) clean runs: non-200 responses in " + bad.size() + " run(s):");
        bad.forEach(report::line);
    }

    /** In an over run 200 and 503 are both expected; anything else means overload is not handled cleanly. */
    private void overNote() {
        List<String> bad = results.stream()
                .filter(r -> r.plan().kind() == Kind.OVER && !r.stats().problems(true).isEmpty())
                .map(r -> "    " + r.title() + ": " + r.stats().problems(true))
                .toList();
        if (bad.isEmpty()) {
            report.line("(3) over runs failed only with 503: yes.");
            return;
        }
        report.line("(3) over runs failed only with 503: no. Other failures:");
        bad.forEach(report::line);
    }

    private void isolationNote() {
        Stats flood = qrFlooded.stats();
        double alone = qrAlone.stats().percentileMs(95);
        double flooded = flood.percentileMs(95);
        if (Double.isNaN(alone) || Double.isNaN(flooded)) {
            report.line("(4) QR isolation: NOT OK (no 200 responses to compare: p95 alone " + Report.fmt1(alone)
                    + " ms, p95 under flood " + Report.fmt1(flooded) + " ms)");
            return;
        }
        double limit = Math.max(3 * alone, alone + 50);
        long nonOk = flood.nonOk();
        boolean ok = flooded <= limit && nonOk == 0;
        report.line(String.format(Locale.ROOT,
                "(4) QR isolation: %s (p95 alone %.1f ms, p95 under flood %.1f ms, limit %.1f ms = max(3 x alone, alone + 50);"
                        + " non-200 QR responses during the flood: %d%s)",
                ok ? "OK" : "NOT OK", alone, flooded, limit, nonOk, nonOk > 0 ? " [" + flood.problems(false) + "]" : ""));
    }

    private static void progress(String message) {
        System.err.println("[loadtest] " + message);
    }

    /** HTTP/1.1 is forced so every request is a plain request/response on its own connection slot. */
    private static HttpClient newClient() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(REQUEST_TIMEOUT)
                .build();
    }

    // ------------------------------------------------------------------ Configuration

    static final class ConfigException extends Exception {
        private static final long serialVersionUID = 1L;

        ConfigException(String message) { super(message); }
    }

    /** Never printed with the secrets: Api.toString() leaves them out. */
    record Api(String name, String host, String secret) {
        @Override
        public String toString() { return name + " (" + host + ")"; }
    }

    record Config(String target, int secs, int rows, Path out, Api qr, Api xlsx, Api fuzzy) {

        static Config fromEnv() throws ConfigException {
            List<String> missing = new ArrayList<>();
            String qrSecret = secret("QR_PROXY_SECRET", missing);
            String xlsxSecret = secret("XLSX_PROXY_SECRET", missing);
            String fuzzySecret = secret("FUZZY_PROXY_SECRET", missing);
            if (!missing.isEmpty()) {
                throw new ConfigException("Missing environment variable(s): " + String.join(", ", missing));
            }
            int secs = intEnv("SECS", "1".equals(env("QUICK", "")) ? 6 : 15, 1, 3600);
            int rows = intEnv("ROWS", 2000, 1, MAX_ROWS);
            return new Config(parseTarget(), secs, rows, Path.of(env("OUT", "./results")),
                    new Api("qr", env("QR_HOST", "qr.localhost"), qrSecret),
                    new Api("xlsx", env("XLSX_HOST", "xlsx.localhost"), xlsxSecret),
                    new Api("fuzzy", env("FUZZY_HOST", "fuzzy.localhost"), fuzzySecret));
        }

        /** Only the name is ever reported, never the value. Control characters would break the header line. */
        private static String secret(String name, List<String> missing) throws ConfigException {
            String value = System.getenv(name);
            if (value == null || value.isBlank()) {
                missing.add(name);
                return null;
            }
            if (value.strip().chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
                throw new ConfigException(name + " contains control characters.");
            }
            return value.strip();
        }

        private static String parseTarget() throws ConfigException {
            String value = env("TARGET", "http://foundry:8080");
            while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
            try {
                URI uri = URI.create(value);
                boolean http = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
                if (http && uri.getHost() != null) return value;
            } catch (IllegalArgumentException e) {
                // falls through to the error below
            }
            throw new ConfigException("TARGET must be an http(s) URL such as http://foundry:8080");
        }

        private static String env(String name, String fallback) {
            String value = System.getenv(name);
            return value == null || value.isBlank() ? fallback : value.strip();
        }

        private static int intEnv(String name, int fallback, int min, int max) throws ConfigException {
            String value = env(name, null);
            if (value == null) return fallback;
            try {
                int n = Integer.parseInt(value);
                if (n >= min && n <= max) return n;
            } catch (NumberFormatException e) {
                // falls through to the error below
            }
            throw new ConfigException(name + " must be an integer from " + min + " to " + max + ".");
        }
    }

    // ------------------------------------------------------------------ Routes and test data

    enum Kind {
        CLEAN, OVER;

        String text() { return name().toLowerCase(Locale.ROOT); }
    }

    /** One request shape. The HttpRequest built from it is immutable and reused by every worker. */
    record Route(String name, Api api, String path, byte[] body, String contentType, boolean authenticated,
                 int expectedRows) {

        static Route get(String name, Api api, String path) {
            return new Route(name, api, path, null, null, true, NO_ROW_CHECK);
        }

        static Route post(String name, Api api, String path, byte[] body, String contentType, int expectedRows) {
            return new Route(name, api, path, body, contentType, true, expectedRows);
        }

        static Route health(Api api) {
            return new Route("/health", api, "/health", null, null, false, NO_ROW_CHECK);
        }

        HttpRequest toRequest(String target) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(target + path))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Host", api.host());
            if (authenticated) b.header(SECRET_HEADER, api.secret());
            if (body == null) return b.GET().build();
            return b.header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        }
    }

    record Plan(String label, Route route, int c, Kind kind) {}

    record Routes(Route qr, Route code128, Route convert, Route inspect, Route convertSmall,
                  Route similarity, Route match, Route dedupe) {

        static Routes build(Config cfg) {
            TestData data = TestData.generate();
            byte[] medium = Workbook.build(cfg.rows(), data.names());
            byte[] small = Workbook.build(2, data.names());
            Api qr = cfg.qr();
            Api xlsx = cfg.xlsx();
            Api fuzzy = cfg.fuzzy();
            return new Routes(
                    Route.get("/qr", qr, "/qr?data=https://example.com"),
                    Route.get("/code128", qr, "/code128?data=ABC-123456"),
                    Route.post("/convert", xlsx, "/convert", medium, OCTET, cfg.rows()),
                    Route.post("/inspect", xlsx, "/inspect", medium, OCTET, NO_ROW_CHECK),
                    Route.post("/convert small", xlsx, "/convert", small, OCTET, 2),
                    Route.get("/similarity", fuzzy, "/similarity?a=Jon%20Smith&b=John%20Smyth"),
                    Route.post("/match", fuzzy, "/match", data.matchBody(), JSON, NO_ROW_CHECK),
                    Route.post("/dedupe", fuzzy, "/dedupe", data.dedupeBody(), JSON, NO_ROW_CHECK));
        }

        List<Route> mainSeven() {
            return List.of(qr, code128, convert, inspect, similarity, match, dedupe);
        }

        List<Route> sanityRoutes() {
            List<Route> all = new ArrayList<>(mainSeven());
            all.add(convertSmall);
            return all;
        }
    }

    /** Person names from a fixed seed, so every run sends exactly the same bytes. */
    record TestData(List<String> names, byte[] matchBody, byte[] dedupeBody) {
        private static final String[] FIRST = {
            "James", "Mary", "Robert", "Patricia", "Michael", "Jennifer", "William", "Linda", "David", "Elizabeth",
            "Richard", "Barbara", "Joseph", "Susan", "Thomas", "Jessica", "Charles", "Sarah", "Christopher", "Karen",
            "Daniel", "Nancy", "Matthew", "Lisa", "Anthony", "Betty", "Mark", "Margaret", "Donald", "Sandra",
            "Steven", "Ashley", "Andrew", "Kimberly", "Joshua", "Emily", "Kenneth", "Donna", "Kevin", "Michelle"};
        private static final String[] LAST = {
            "Smith", "Johnson", "Williams", "Brown", "Jones", "Garcia", "Miller", "Davis", "Rodriguez", "Martinez",
            "Hernandez", "Lopez", "Gonzalez", "Wilson", "Anderson", "Thomas", "Taylor", "Moore", "Jackson", "Martin",
            "Thompson", "White", "Harris", "Sanchez", "Clark", "Ramirez", "Lewis", "Robinson", "Walker", "Young",
            "Allen", "King", "Wright", "Scott", "Torres", "Nguyen", "Hill", "Flores", "Green", "Adams"};
        private static final int CHOICES = 500;
        private static final int DEDUPE_BASES = 100;

        static TestData generate() {
            Random rnd = new Random(SEED);
            List<String> pool = new ArrayList<>();
            for (String first : FIRST) for (String last : LAST) pool.add(first + " " + last);
            Collections.shuffle(pool, rnd);
            List<String> choices = List.copyOf(pool.subList(0, CHOICES));
            String query = typo(choices.get(rnd.nextInt(CHOICES)), rnd);
            String match = "{\"query\":" + jsonString(query) + ",\"choices\":" + jsonArray(choices) + ",\"limit\":5}";
            String dedupe = "{\"items\":" + jsonArray(dedupeItems(pool, rnd)) + ",\"threshold\":90}";
            return new TestData(choices, utf8(match), utf8(dedupe));
        }

        /** 100 names plus one near-duplicate of each, shuffled so duplicates are not neighbours. */
        private static List<String> dedupeItems(List<String> pool, Random rnd) {
            List<String> items = new ArrayList<>();
            for (String base : pool.subList(CHOICES, CHOICES + DEDUPE_BASES)) {
                items.add(base);
                items.add(typo(base, rnd));
            }
            Collections.shuffle(items, rnd);
            return items;
        }

        /**
         * One deletion, substitution or swap. The first letter of a word is never touched: the default dedupe
         * scorer sorts words, and a changed first letter could reorder them and hide the near-duplicate.
         */
        static String typo(String name, Random rnd) {
            int i = innerPosition(name, rnd);
            StringBuilder sb = new StringBuilder(name);
            switch (rnd.nextInt(3)) {
                case 0 -> sb.deleteCharAt(i);
                case 1 -> sb.setCharAt(i, otherLetter(name.charAt(i), rnd));
                default -> swapWithNext(sb, i, rnd);
            }
            return sb.toString();
        }

        private static int innerPosition(String s, Random rnd) {
            List<Integer> positions = new ArrayList<>();
            for (int i = 1; i < s.length(); i++) {
                if (Character.isLetter(s.charAt(i)) && Character.isLetter(s.charAt(i - 1))) positions.add(i);
            }
            return positions.get(rnd.nextInt(positions.size()));
        }

        private static void swapWithNext(StringBuilder sb, int i, Random rnd) {
            boolean canSwap = i + 1 < sb.length() && Character.isLetter(sb.charAt(i + 1)) && sb.charAt(i) != sb.charAt(i + 1);
            if (!canSwap) {
                sb.setCharAt(i, otherLetter(sb.charAt(i), rnd));
                return;
            }
            char c = sb.charAt(i);
            sb.setCharAt(i, sb.charAt(i + 1));
            sb.setCharAt(i + 1, c);
        }

        private static char otherLetter(char c, Random rnd) {
            char lower = Character.toLowerCase(c);
            char r;
            do {
                r = (char) ('a' + rnd.nextInt(26));
            } while (r == lower);
            return r;
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String jsonArray(List<String> items) {
        return items.stream().map(LoadTest::jsonString).collect(Collectors.joining(",", "[", "]"));
    }

    private static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') sb.append('\\').append(ch);
            else if (ch < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
            else sb.append(ch);
        }
        return sb.append('"').toString();
    }

    // ------------------------------------------------------------------ Workbook (.xlsx built in memory)

    /**
     * A minimal but complete .xlsx: one sheet "People" with columns id, name, city, age, score. The server reads only
     * the workbook, its rels, sharedStrings, styles and worksheets; the content types and root rels are there so the
     * same bytes would also open in a spreadsheet program. Strings go through the shared-string table, as Excel does.
     */
    static final class Workbook {
        private static final String NS_MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
        private static final String NS_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
        private static final String NS_PKG_REL = "http://schemas.openxmlformats.org/package/2006/relationships";
        private static final String DECL = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n";
        private static final String CT = "application/vnd.openxmlformats-officedocument.spreadsheetml.";
        private static final String[] HEADERS = {"id", "name", "city", "age", "score"};
        private static final String COLUMNS = "ABCDE";
        private static final String[] CITIES = {
            "Berlin", "Lisbon", "Austin", "Osaka", "Toronto", "Nairobi", "Lyon", "Porto", "Denver", "Krakow",
            "Dublin", "Seoul"};

        private static final String CONTENT_TYPES = DECL
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"" + CT + "sheet.main+xml\"/>"
                + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"" + CT + "worksheet+xml\"/>"
                + "<Override PartName=\"/xl/sharedStrings.xml\" ContentType=\"" + CT + "sharedStrings+xml\"/>"
                + "<Override PartName=\"/xl/styles.xml\" ContentType=\"" + CT + "styles+xml\"/>"
                + "</Types>";

        private static final String ROOT_RELS = DECL
                + "<Relationships xmlns=\"" + NS_PKG_REL + "\">"
                + "<Relationship Id=\"rId1\" Type=\"" + NS_REL + "/officeDocument\" Target=\"xl/workbook.xml\"/>"
                + "</Relationships>";

        // The server finds the sheet part through r:id -> xl/_rels/workbook.xml.rels.
        private static final String WORKBOOK = DECL
                + "<workbook xmlns=\"" + NS_MAIN + "\" xmlns:r=\"" + NS_REL + "\">"
                + "<sheets><sheet name=\"People\" sheetId=\"1\" r:id=\"rId1\"/></sheets>"
                + "</workbook>";

        private static final String WORKBOOK_RELS = DECL
                + "<Relationships xmlns=\"" + NS_PKG_REL + "\">"
                + "<Relationship Id=\"rId1\" Type=\"" + NS_REL + "/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
                + "<Relationship Id=\"rId2\" Type=\"" + NS_REL + "/styles\" Target=\"styles.xml\"/>"
                + "<Relationship Id=\"rId3\" Type=\"" + NS_REL + "/sharedStrings\" Target=\"sharedStrings.xml\"/>"
                + "</Relationships>";

        // One cell format with numFmtId 0 (General), so no number is mistaken for a date.
        private static final String STYLES = DECL
                + "<styleSheet xmlns=\"" + NS_MAIN + "\">"
                + "<fonts count=\"1\"><font><sz val=\"11\"/><name val=\"Calibri\"/></font></fonts>"
                + "<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill>"
                + "<fill><patternFill patternType=\"gray125\"/></fill></fills>"
                + "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>"
                + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
                + "<cellXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/></cellXfs>"
                + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
                + "</styleSheet>";

        private Workbook() {}

        static byte[] build(int rows, List<String> names) {
            SharedStrings strings = new SharedStrings();
            String sheet = sheetXml(rows, names, strings);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                put(zip, "[Content_Types].xml", CONTENT_TYPES);
                put(zip, "_rels/.rels", ROOT_RELS);
                put(zip, "xl/workbook.xml", WORKBOOK);
                put(zip, "xl/_rels/workbook.xml.rels", WORKBOOK_RELS);
                put(zip, "xl/styles.xml", STYLES);
                put(zip, "xl/sharedStrings.xml", strings.toXml());
                put(zip, "xl/worksheets/sheet1.xml", sheet);
            } catch (IOException e) {
                throw new UncheckedIOException(e);   // in-memory streams do not fail; this would be a JDK bug
            }
            return bytes.toByteArray();
        }

        private static void put(ZipOutputStream zip, String name, String content) throws IOException {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(utf8(content));
            zip.closeEntry();
        }

        private static String sheetXml(int rows, List<String> names, SharedStrings strings) {
            Random rnd = new Random(SEED);
            StringBuilder xml = new StringBuilder(160 * (rows + 1));
            xml.append(DECL).append("<worksheet xmlns=\"").append(NS_MAIN).append("\"><sheetData>");
            xml.append("<row r=\"1\">");
            for (int col = 0; col < HEADERS.length; col++) stringCell(xml, col, 1, strings.indexOf(HEADERS[col]));
            xml.append("</row>");
            for (int i = 0; i < rows; i++) appendDataRow(xml, i, names, strings, rnd);
            return xml.append("</sheetData></worksheet>").toString();
        }

        private static void appendDataRow(StringBuilder xml, int i, List<String> names, SharedStrings strings, Random rnd) {
            int r = i + 2;   // row 1 is the header
            int tenths = rnd.nextInt(1000);
            xml.append("<row r=\"").append(r).append("\">");
            numberCell(xml, 0, r, String.valueOf(i + 1));
            stringCell(xml, 1, r, strings.indexOf(names.get(i % names.size())));
            stringCell(xml, 2, r, strings.indexOf(CITIES[rnd.nextInt(CITIES.length)]));
            numberCell(xml, 3, r, String.valueOf(18 + rnd.nextInt(63)));
            numberCell(xml, 4, r, tenths / 10 + "." + tenths % 10);
            xml.append("</row>");
        }

        private static void stringCell(StringBuilder xml, int col, int row, int index) {
            xml.append("<c r=\"").append(COLUMNS.charAt(col)).append(row).append("\" t=\"s\"><v>")
                    .append(index).append("</v></c>");
        }

        private static void numberCell(StringBuilder xml, int col, int row, String value) {
            xml.append("<c r=\"").append(COLUMNS.charAt(col)).append(row).append("\"><v>")
                    .append(value).append("</v></c>");
        }
    }

    static final class SharedStrings {
        private final Map<String, Integer> index = new LinkedHashMap<>();
        private int references;

        int indexOf(String s) {
            references++;
            Integer i = index.get(s);
            if (i == null) {
                i = index.size();
                index.put(s, i);
            }
            return i;
        }

        String toXml() {
            StringBuilder xml = new StringBuilder(Workbook.DECL);
            xml.append("<sst xmlns=\"").append(Workbook.NS_MAIN).append("\" count=\"").append(references)
                    .append("\" uniqueCount=\"").append(index.size()).append("\">");
            for (String s : index.keySet()) xml.append("<si><t>").append(xmlEscape(s)).append("</t></si>");
            return xml.append("</sst>").toString();
        }

        private static String xmlEscape(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
        }
    }

    // ------------------------------------------------------------------ Load generation (closed loop)

    /**
     * c workers sharing one HttpClient. Closed loop: each worker sends its next request only after the previous
     * response body was read in full, so concurrency never exceeds c.
     */
    static final class Load {
        private final HttpClient client = newClient();
        private final List<Worker> workers = new ArrayList<>();
        private final List<Thread> threads = new ArrayList<>();
        private final long startNanos = System.nanoTime();

        private Load() {}

        static Load start(String target, Route route, int c, BooleanSupplier keepGoing) {
            Load load = new Load();
            HttpRequest request = route.toRequest(target);
            for (int i = 0; i < c; i++) {
                Worker worker = new Worker(load.client, request, keepGoing);
                load.workers.add(worker);
                load.threads.add(Thread.ofPlatform().daemon(true).name("load" + route.name() + "-" + i).start(worker));
            }
            return load;
        }

        /** Waits for every in-flight request, so the seconds include the tail after the deadline. */
        Stats await() throws InterruptedException {
            for (Thread t : threads) t.join();
            double seconds = (System.nanoTime() - startNanos) / 1e9;
            client.close();
            return Stats.merge(workers, seconds);
        }
    }

    /** Each worker keeps its own counters, so no locking is needed; they are merged after join(). */
    static final class Worker implements Runnable {
        private final HttpClient client;
        private final HttpRequest request;
        private final BooleanSupplier keepGoing;
        final Map<Integer, Long> statuses = new TreeMap<>();
        final LongList latencies = new LongList();
        long errors;

        Worker(HttpClient client, HttpRequest request, BooleanSupplier keepGoing) {
            this.client = client;
            this.request = request;
            this.keepGoing = keepGoing;
        }

        @Override
        public void run() {
            while (keepGoing.getAsBoolean() && !Thread.currentThread().isInterrupted()) sendOnce();
        }

        private void sendOnce() {
            long start = System.nanoTime();
            try {
                HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                long nanos = System.nanoTime() - start;
                statuses.merge(response.statusCode(), 1L, Long::sum);
                if (response.statusCode() == 200) latencies.add(nanos);
            } catch (IOException e) {
                errors++;   // connection refused/reset and HttpTimeoutException (an IOException) land here
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A growable long[]; boxing every latency into a List<Long> would add GC noise to the measurement. */
    static final class LongList {
        private long[] values = new long[1024];
        private int size;

        void add(long v) {
            if (size == values.length) values = Arrays.copyOf(values, size * 2);
            values[size++] = v;
        }

        void addAll(LongList other) {
            if (size + other.size > values.length) values = Arrays.copyOf(values, Math.max(size + other.size, size * 2));
            System.arraycopy(other.values, 0, values, size, other.size);
            size += other.size;
        }

        long[] toSortedArray() {
            long[] copy = Arrays.copyOf(values, size);
            Arrays.sort(copy);
            return copy;
        }
    }

    // ------------------------------------------------------------------ Statistics

    /** One run's counts; latencies are nanoseconds of 200 responses only, sorted. */
    record Stats(double seconds, Map<Integer, Long> statuses, long errors, long[] latencies) {

        static Stats merge(List<Worker> workers, double seconds) {
            Map<Integer, Long> statuses = new TreeMap<>();
            LongList all = new LongList();
            long errors = 0;
            for (Worker w : workers) {
                w.statuses.forEach((status, n) -> statuses.merge(status, n, Long::sum));
                all.addAll(w.latencies);
                errors += w.errors;
            }
            return new Stats(seconds, statuses, errors, all.toSortedArray());
        }

        long count(int status) { return statuses.getOrDefault(status, 0L); }

        long ok() { return count(200); }

        long unavailable() { return count(503); }

        long requests() {
            return statuses.values().stream().mapToLong(Long::longValue).sum() + errors;
        }

        long other() { return requests() - errors - ok() - unavailable(); }

        long nonOk() { return requests() - ok(); }

        double reqPerSec() { return requests() / seconds; }

        double okPerSec() { return ok() / seconds; }

        /** Nearest-rank percentile; NaN when there was no 200 response. */
        double percentileMs(double p) {
            int n = latencies.length;
            if (n == 0) return Double.NaN;
            int rank = (int) Math.ceil(p / 100 * n);
            return latencies[Math.max(rank, 1) - 1] / 1e6;
        }

        double maxMs() { return latencies.length == 0 ? Double.NaN : latencies[latencies.length - 1] / 1e6; }

        /** Statuses other than 200 and 503, as "403:2 500:1". */
        String otherDetail() {
            return statuses.entrySet().stream()
                    .filter(e -> e.getKey() != 200 && e.getKey() != 503)
                    .map(e -> e.getKey() + ":" + e.getValue())
                    .collect(Collectors.joining(" "));
        }

        /** Everything that is not a 200 (and, for over runs, not a 503), plus connection errors. */
        String problems(boolean ignore503) {
            List<String> parts = new ArrayList<>();
            if (!ignore503 && unavailable() > 0) parts.add("503:" + unavailable());
            if (!otherDetail().isEmpty()) parts.add(otherDetail());
            if (errors > 0) parts.add("errors:" + errors);
            return String.join(" ", parts);
        }
    }

    record RunResult(Plan plan, Stats stats) {
        String title() { return plan.label() + " " + plan.route().name() + " c=" + plan.c(); }
    }

    // ------------------------------------------------------------------ Output

    /** summary.txt, runs.csv and stdout, flushed after every line so a crash keeps everything up to that point. */
    static final class Report implements AutoCloseable {
        private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
        private static final String ROW = "%-13s %-12s %4s %-5s %8s %8s %8s %7s %6s %6s %6s %8s %8s %8s %8s  %s";
        private static final String CSV_HEADER = "label,route,c,kind,requests,seconds,req_per_s,ok_per_s,status_200,"
                + "status_503,other,other_detail,errors,p50_ms,p95_ms,p99_ms,max_ms";

        private final Path dir;
        private final PrintWriter summary;
        private final PrintWriter csv;

        private Report(Path dir, PrintWriter summary, PrintWriter csv) {
            this.dir = dir;
            this.summary = summary;
            this.csv = csv;
        }

        static Report open(Config cfg, Instant start) throws IOException {
            Path dir = cfg.out().resolve(STAMP.format(start));
            Files.createDirectories(dir);
            PrintWriter summary = new PrintWriter(Files.newBufferedWriter(dir.resolve("summary.txt"), StandardCharsets.UTF_8));
            PrintWriter csv = new PrintWriter(Files.newBufferedWriter(dir.resolve("runs.csv"), StandardCharsets.UTF_8));
            csv.println(CSV_HEADER);
            csv.flush();
            return new Report(dir, summary, csv);
        }

        void line(String text) {
            System.out.println(text);
            summary.println(text);
            summary.flush();
        }

        void section(String heading) {
            line("");
            line(heading);
        }

        void header(Config cfg, Instant start) {
            line("apifoundry load test");
            line("start (UTC):  " + start);
            line("target:       " + cfg.target());
            line("hosts:        qr=" + cfg.qr().host() + " xlsx=" + cfg.xlsx().host() + " fuzzy=" + cfg.fuzzy().host());
            line("SECS:         " + cfg.secs() + " per run, 2 s pause between runs");
            line("ROWS:         " + cfg.rows() + " data rows in the medium workbook");
            line("JDK:          " + Runtime.version() + " (" + System.getProperty("java.vm.name") + ")");
            line("visible CPUs: " + Runtime.getRuntime().availableProcessors() + " (of this load-test container)");
            line("latency:      ms, 200 responses only; req/s counts every response, ok_per_s only the 200s");
        }

        void columns() {
            line(String.format(Locale.ROOT, ROW, "label", "route", "c", "kind", "requests", "req/s", "ok_per_s",
                    "200", "503", "other", "errors", "p50", "p95", "p99", "max", "other statuses").stripTrailing());
        }

        void run(RunResult r) {
            Stats s = r.stats();
            Plan p = r.plan();
            line(String.format(Locale.ROOT, ROW, p.label(), p.route().name(), p.c(), p.kind().text(), s.requests(),
                    fmt1(s.reqPerSec()), fmt1(s.okPerSec()), s.ok(), s.unavailable(), s.other(), s.errors(),
                    fmt1(s.percentileMs(50)), fmt1(s.percentileMs(95)), fmt1(s.percentileMs(99)), fmt1(s.maxMs()),
                    s.otherDetail()).stripTrailing());
            csv.println(String.join(",", quote(p.label()), quote(p.route().name()), String.valueOf(p.c()), p.kind().text(),
                    String.valueOf(s.requests()), csvNum(s.seconds()), csvNum(s.reqPerSec()), csvNum(s.okPerSec()),
                    String.valueOf(s.ok()), String.valueOf(s.unavailable()), String.valueOf(s.other()),
                    quote(s.otherDetail()), String.valueOf(s.errors()), csvNum(s.percentileMs(50)),
                    csvNum(s.percentileMs(95)), csvNum(s.percentileMs(99)), csvNum(s.maxMs())));
            csv.flush();
        }

        static String fmt1(double v) {
            return Double.isNaN(v) ? "-" : String.format(Locale.ROOT, "%.1f", v);
        }

        private static String csvNum(double v) {
            return Double.isNaN(v) ? "" : String.format(Locale.ROOT, "%.2f", v);
        }

        private static String quote(String s) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }

        @Override
        public void close() {
            summary.close();
            csv.close();
            progress("results written to " + dir.toAbsolutePath());
        }
    }
}
