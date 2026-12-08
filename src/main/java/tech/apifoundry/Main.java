package tech.apifoundry;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/**
 * Wires and starts the APIs.
 * <pre>
 *   java -jar apifoundry.jar [port]         start (port argument wins over APIFOUNDRY_PORT, default 8080)
 *   java -jar apifoundry.jar --healthcheck  GET http://127.0.0.1:9090/health, exit 0 if 200 else 1
 * </pre>
 */
public final class Main {

    static final String VERSION = "0.1.0";
    private static final List<String> KNOWN = List.of("qr", "xlsx", "fuzzy");

    private Main() {}

    public static void main(String[] args) throws IOException {
        if (args.length > 0 && args[0].equals("--healthcheck")) {
            System.exit(healthcheck());
            return;
        }
        String portArg = args.length > 0 ? args[0].trim() : null;
        if (portArg != null && !portArg.matches("\\d{1,5}")) {
            fail("Invalid port '" + args[0] + "'. Usage: [port] | --healthcheck");
            return;
        }
        Function<String, String> env = key -> portArg != null && key.equals("APIFOUNDRY_PORT") ? portArg : System.getenv(key);

        Server server = new Server(env);
        List<Template> apis = new ArrayList<>();
        int port;
        try {
            for (String name : selectedApis(env)) {
                Set<String> hosts = hosts(env, name);
                String secret = env.apply(name.toUpperCase(Locale.ROOT) + "_PROXY_SECRET");
                Template api = switch (name) {
                    case "qr" -> new QrBarcode(hosts, secret);
                    case "xlsx" -> new XlsxToJson(hosts, secret);
                    default -> new FuzzyMatch(hosts, secret);
                };
                server.add(api);
                apis.add(api);
            }
            port = server.start();
        } catch (IllegalArgumentException | IllegalStateException e) {
            fail(e.getMessage());
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "apifoundry-shutdown"));

        String admin = env.apply("APIFOUNDRY_ADMIN_PORT");
        System.out.println("apifoundry " + VERSION + " started on :" + port + " (admin :" + (admin == null || admin.isBlank() ? "9090" : admin.trim()) + ")");
        for (Template t : apis) {
            String name = t.config().name();
            System.out.println("  " + name + "  hosts=" + String.join(",", t.config().hosts()) + "  secret=" + (t.secretConfigured() ? "set" : "NOT SET"));
            if (!t.secretConfigured()) {
                System.err.println("WARNING: " + name.toUpperCase(Locale.ROOT) + "_PROXY_SECRET is not set; " + name
                        + " routes answer 503 'service not configured' (/health still answers).");
            }
        }
    }

    /** APIFOUNDRY_APIS, default qr,xlsx,fuzzy. An unknown name fails the start. */
    private static Set<String> selectedApis(Function<String, String> env) {
        String list = env.apply("APIFOUNDRY_APIS");
        Set<String> wanted = new LinkedHashSet<>();
        for (String s : (list == null || list.isBlank() ? String.join(",", KNOWN) : list).split(",")) {
            String n = s.trim().toLowerCase(Locale.ROOT);
            if (n.isEmpty()) continue;
            if (!KNOWN.contains(n)) throw new IllegalArgumentException("Unknown API '" + n + "' in APIFOUNDRY_APIS; known: " + String.join(", ", KNOWN) + ".");
            wanted.add(n);
        }
        if (wanted.isEmpty()) throw new IllegalArgumentException("APIFOUNDRY_APIS selects no API.");
        return wanted;
    }

    /** {@code <NAME>_HOSTS} (none by default); {@code <name>.localhost} is always added. */
    private static Set<String> hosts(Function<String, String> env, String name) {
        String v = env.apply(name.toUpperCase(Locale.ROOT) + "_HOSTS");
        if (v == null || v.isBlank()) v = name + ".localhost";
        Set<String> out = new LinkedHashSet<>();
        for (String h : v.split(",")) {
            String t = h.trim();
            if (!t.isEmpty()) out.add(t);
        }
        out.add(name + ".localhost");
        return Collections.unmodifiableSet(out);
    }

    /** Uses HttpURLConnection (java.base), not java.net.http, so the jlink image stays java.base + jdk.httpserver. */
    private static int healthcheck() {
        String p = System.getenv("APIFOUNDRY_ADMIN_PORT");
        String port = p == null || p.isBlank() ? "9090" : p.trim();
        try {
            HttpURLConnection c = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/health").toURL().openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(3000);
            int code = c.getResponseCode();
            try (InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream()) {
                if (in != null) in.readAllBytes();
            }
            c.disconnect();
            return code == 200 ? 0 : 1;
        } catch (IOException | RuntimeException e) {
            return 1;
        }
    }

    private static void fail(String message) {
        System.err.println("apifoundry: " + message);
        System.exit(1);
    }
}
