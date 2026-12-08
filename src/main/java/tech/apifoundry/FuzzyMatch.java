package tech.apifoundry;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.ToDoubleBiFunction;

/**
 * FuzzyMatch, HEAVY lane. Edit distances and RapidFuzz-style ratios are ported from the batch
 * FuzzyMatch; {@code /diff} and {@code /phonetic} are not ported, and {@code /similarity} has no {@code phonetic} field.
 */
public final class FuzzyMatch extends Template {

    static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    static final int MAX_CHOICES = 20_000;
    static final int MAX_DEDUPE = 2_000;
    static final int MAX_PAIR_CHARS = 10_000;
    static final int MAX_DAMERAU_CHARS = 2_000;   // the full Damerau matrix is (n+2)(m+2) ints

    public FuzzyMatch(Set<String> hosts, String secret) {
        super(new Config("fuzzy", Main.VERSION, hosts, secret, MAX_BODY_BYTES, 0, 6));
        route(Set.of("GET", "POST"), "/similarity", Lane.HEAVY, null, FuzzyMatch::similarity);
        post("/match", Lane.HEAVY, FuzzyMatch::match);
        post("/dedupe", Lane.HEAVY, FuzzyMatch::dedupe);
    }

    /** RapidFuzz default_process: lowercase, non-alphanumerics → space, trim; plus accent folding. */
    static String normalize(String s) {
        String t = Normalizer.normalize(s, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            sb.append(Character.isLetterOrDigit(ch) ? ch : ' ');
        }
        return sb.toString().strip();
    }

    private static double r2(double v) { return Math.round(v * 100) / 100.0; }
    private static double r4(double v) { return Math.round(v * 10000) / 10000.0; }

    private static String limitMessage(String what) {
        return what + " is limited to " + MAX_PAIR_CHARS + " characters.";
    }

    // ------------------------------------------------------------------ GET|POST /similarity

    static Reply similarity(Ctx c) {
        String a, b;
        boolean norm;
        if (c.isPost() && c.body().length > 0) {
            Map<String, Object> m = Body.object(c);
            a = Body.str(m, "a", true);
            b = Body.str(m, "b", true);
            norm = Body.bool(m, "normalize", c.boolParam("normalize", true));
        } else {
            a = c.query().get("a");
            b = c.query().get("b");
            if (a == null || b == null) throw new IllegalArgumentException("Parameters 'a' and 'b' are required.");
            norm = c.boolParam("normalize", true);
        }
        if (a.length() > MAX_PAIR_CHARS || b.length() > MAX_PAIR_CHARS) throw new IllegalArgumentException(limitMessage("Each string"));
        String x = norm ? normalize(a) : a, y = norm ? normalize(b) : b;
        if (x.length() > MAX_PAIR_CHARS || y.length() > MAX_PAIR_CHARS) throw new IllegalArgumentException(limitMessage("Each normalized string"));
        int max = Math.max(x.length(), y.length());
        int lev = Edit.levenshtein(x, y);
        Template.checkpoint();
        int osa = Edit.osa(x, y);
        Template.checkpoint();
        Integer dam = x.length() <= MAX_DAMERAU_CHARS && y.length() <= MAX_DAMERAU_CHARS ? Edit.damerau(x, y) : null;
        Template.checkpoint();
        int lcs = Edit.lcsSeq(x, y);
        Template.checkpoint();
        Map<String, Object> scores = new LinkedHashMap<>();
        scores.put("levenshtein", Json.obj("distance", lev, "similarity", r4(Edit.normSim(lev, max))));
        scores.put("damerauLevenshtein", dam == null ? null : Json.obj("distance", dam, "similarity", r4(Edit.normSim(dam, max))));
        scores.put("optimalStringAlignment", Json.obj("distance", osa, "similarity", r4(Edit.normSim(osa, max))));
        scores.put("hamming", x.length() == y.length() ? Json.obj("distance", Edit.hamming(x, y), "similarity", r4(Edit.normSim(Edit.hamming(x, y), max))) : null);
        scores.put("jaro", r4(Edit.jaro(x, y)));
        scores.put("jaroWinkler", r4(Edit.jaroWinkler(x, y)));
        scores.put("longestCommonSubsequence", Json.obj("length", lcs, "similarity", r4(max == 0 ? 1 : (double) lcs / max)));
        Template.checkpoint();
        String sub = Edit.longestCommonSubstring(x, y);
        scores.put("longestCommonSubstring", Json.obj("value", sub, "length", sub.length()));
        scores.put("diceBigram", r4(Edit.dice(x, y)));
        scores.put("jaccardTokens", r4(Edit.jaccardTokens(x, y)));
        scores.put("cosineTokens", r4(Edit.cosineTokens(x, y)));
        Template.checkpoint();
        Map<String, Object> fuzz = Json.obj("ratio", r2(Fuzz.ratio(x, y)), "partialRatio", r2(Fuzz.partialRatio(x, y)),
                "tokenSortRatio", r2(Fuzz.tokenSortRatio(x, y)), "tokenSetRatio", r2(Fuzz.tokenSetRatio(x, y)),
                "partialTokenRatio", r2(Fuzz.partialTokenRatio(x, y)), "wRatio", r2(Fuzz.wRatio(x, y)));
        return Reply.json(200, Json.obj("a", a, "b", b, "normalized", norm ? Json.obj("a", x, "b", y) : null, "scores", scores, "fuzz", fuzz));
    }

    // ------------------------------------------------------------------ POST /match

    static Reply match(Ctx c) {
        Map<String, Object> m = Body.object(c);
        String query = Body.str(m, "query", true);
        List<String> choices = Body.strList(m, "choices", MAX_CHOICES);
        String scorerName = Body.str(m, "scorer", false);
        String key = Scorers.key(scorerName, "wratio");
        ToDoubleBiFunction<String, String> sc = Scorers.get(key);
        int limit = Body.num(m, "limit", 5, 1, MAX_CHOICES);
        int threshold = Body.num(m, "threshold", 0, 0, 100);
        boolean norm = Body.bool(m, "normalize", true);
        if (query.length() > MAX_PAIR_CHARS) throw new IllegalArgumentException(limitMessage("Query"));
        String q = norm ? normalize(query) : query;
        if (q.length() > MAX_PAIR_CHARS) throw new IllegalArgumentException(limitMessage("Query"));
        for (int i = 0; i < choices.size(); i++) {
            if (choices.get(i).length() > MAX_PAIR_CHARS) throw new IllegalArgumentException(limitMessage("Choice " + i));
        }
        if (key.equals("damerau")) Scorers.checkDamerau(q);
        List<double[]> scored = new ArrayList<>();
        for (int i = 0; i < choices.size(); i++) {
            Template.checkpoint();
            String ch = norm ? normalize(choices.get(i)) : choices.get(i);
            if (ch.length() > MAX_PAIR_CHARS) throw new IllegalArgumentException(limitMessage("Choice " + i));
            double s = sc.applyAsDouble(q, ch);
            if (s >= threshold) scored.add(new double[]{s, i});
        }
        scored.sort((u, v) -> u[0] != v[0] ? Double.compare(v[0], u[0]) : Double.compare(u[1], v[1]));
        List<Object> out = new ArrayList<>();
        for (int k = 0; k < Math.min(limit, scored.size()); k++) {
            int idx = (int) scored.get(k)[1];
            out.add(Json.obj("choice", choices.get(idx), "score", r2(scored.get(k)[0]), "index", idx));
        }
        return Reply.json(200, Json.obj("query", query, "scorer", scorerName == null ? "wratio" : scorerName,
                "matches", out, "best", out.isEmpty() ? null : out.get(0), "candidates", choices.size()));
    }

    // ------------------------------------------------------------------ POST /dedupe (transitive grouping, union-find)

    static Reply dedupe(Ctx c) {
        Map<String, Object> m = Body.object(c);
        List<String> items = Body.strList(m, "items", MAX_DEDUPE);
        String key = Scorers.key(Body.str(m, "scorer", false), "tokensortratio");
        ToDoubleBiFunction<String, String> sc = Scorers.get(key);
        int threshold = Body.num(m, "threshold", 90, 1, 100);
        boolean norm = Body.bool(m, "normalize", true);
        int n = items.size();
        String[] k = new String[n];
        for (int i = 0; i < n; i++) {
            if (items.get(i).length() > MAX_PAIR_CHARS) throw new IllegalArgumentException(limitMessage("Item " + i));
            k[i] = norm ? normalize(items.get(i)) : items.get(i);
            if (k[i].length() > MAX_PAIR_CHARS) throw new IllegalArgumentException(limitMessage("Item " + i));
            if (key.equals("damerau")) Scorers.checkDamerau(k[i]);
        }
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        boolean lengthBound = Scorers.lengthBound(key);
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                Template.checkpoint();
                int li = k[i].length(), lj = k[j].length();
                if (lengthBound && li + lj > 0 && 200.0 * Math.min(li, lj) / (li + lj) < threshold) continue;   // ratio can't reach threshold
                double s = k[i].equals(k[j]) ? 100 : sc.applyAsDouble(k[i], k[j]);
                if (s >= threshold) {
                    int ri = find(parent, i), rj = find(parent, j);
                    if (ri != rj) parent[Math.max(ri, rj)] = Math.min(ri, rj);
                }
            }
        }
        Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) groups.computeIfAbsent(find(parent, i), x -> new ArrayList<>()).add(i);
        List<Object> dupGroups = new ArrayList<>();
        List<String> unique = new ArrayList<>();
        for (List<Integer> g : groups.values()) {
            int head = g.get(0);
            unique.add(items.get(head));
            if (g.size() < 2) continue;
            List<Object> members = new ArrayList<>();
            for (int idx : g) {
                Template.checkpoint();
                members.add(Json.obj("index", idx, "value", items.get(idx), "score", idx == head ? 100.0 : r2(sc.applyAsDouble(k[head], k[idx]))));
            }
            dupGroups.add(Json.obj("canonical", items.get(head), "size", g.size(), "members", members));
        }
        return Reply.json(200, Json.obj("total", n, "uniqueCount", unique.size(), "duplicateCount", n - unique.size(),
                "groups", dupGroups, "unique", unique));
    }

    private static int find(int[] p, int x) {
        while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; }
        return x;
    }

    // ------------------------------------------------------------------ Scorers (names: case-insensitive, '_' and '-' ignored)

    static final class Scorers {
        private static final Map<String, ToDoubleBiFunction<String, String>> ALL = new LinkedHashMap<>();
        static {
            ALL.put("wratio", Fuzz::wRatio);
            ALL.put("ratio", Fuzz::ratio);
            ALL.put("partialratio", Fuzz::partialRatio);
            ALL.put("tokensortratio", Fuzz::tokenSortRatio);
            ALL.put("tokensetratio", Fuzz::tokenSetRatio);
            ALL.put("partialtokenratio", Fuzz::partialTokenRatio);
            ALL.put("levenshtein", (a, b) -> 100 * Edit.normSim(Edit.levenshtein(a, b), Math.max(a.length(), b.length())));
            ALL.put("damerau", (a, b) -> {
                checkDamerau(a);
                checkDamerau(b);
                return 100 * Edit.normSim(Edit.damerau(a, b), Math.max(a.length(), b.length()));
            });
            ALL.put("jarowinkler", (a, b) -> 100 * Edit.jaroWinkler(a, b));
            ALL.put("jaro", (a, b) -> 100 * Edit.jaro(a, b));
            ALL.put("dice", (a, b) -> 100 * Edit.dice(a, b));
            ALL.put("jaccard", (a, b) -> 100 * Edit.jaccardTokens(a, b));
            ALL.put("cosine", (a, b) -> 100 * Edit.cosineTokens(a, b));
        }

        static String key(String name, String def) {
            String k = (name == null ? def : name).toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
            if (!ALL.containsKey(k)) {
                throw new IllegalArgumentException("Unknown scorer '" + name + "'. Use one of: wratio, ratio, partialRatio, tokenSortRatio, "
                        + "tokenSetRatio, partialTokenRatio, levenshtein, damerau, jaroWinkler, jaro, dice, jaccard, cosine.");
            }
            return k;
        }

        static ToDoubleBiFunction<String, String> get(String key) { return ALL.get(key); }

        /** Scorers bounded by the length ratio, so a pair whose lengths differ too much can be skipped. */
        static boolean lengthBound(String key) {
            return key.equals("ratio") || key.equals("tokensortratio") || key.equals("levenshtein");
        }

        static void checkDamerau(String s) {
            if (s.length() > MAX_DAMERAU_CHARS) {
                throw new IllegalArgumentException("The damerau scorer is limited to " + MAX_DAMERAU_CHARS + " characters per string.");
            }
        }
    }

    // ------------------------------------------------------------------ JSON body fields

    static final class Body {
        static Map<String, Object> object(Ctx c) {
            Object v;
            try {
                v = Json.parse(new String(c.body(), StandardCharsets.UTF_8));
            } catch (Json.JsonError e) {
                throw new IllegalArgumentException("Malformed JSON body: " + e.getMessage() + " at offset " + e.pos + ".");
            }
            if (v instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked") Map<String, Object> mm = (Map<String, Object>) m;
                return mm;
            }
            throw new IllegalArgumentException("Body must be a JSON object.");
        }

    static String str(Map<String, Object> m, String key, boolean required) {
        Object v = m.get(key);
        if (v == null || v == Json.NULL) { if (required) throw new IllegalArgumentException("Field '" + key + "' is required."); return null; }
        if (v instanceof String s) return s;
        if (v instanceof Json.Num n) return n.raw();
        throw new IllegalArgumentException("Field '" + key + "' must be a string.");
    }

    static List<String> strList(Map<String, Object> m, String key, int max) {
        if (!(m.get(key) instanceof List<?> l)) throw new IllegalArgumentException("Field '" + key + "' must be an array of strings.");
        if (l.size() > max) throw new IllegalArgumentException("Field '" + key + "' accepts at most " + max + " items.");
        List<String> out = new ArrayList<>(l.size());
        for (Object o : l) {
            if (o instanceof String s) out.add(s);
            else if (o instanceof Json.Num n) out.add(n.raw());
            else if (o == Json.NULL) out.add("");
            else throw new IllegalArgumentException("Field '" + key + "' must contain only strings.");
        }
        return out;
    }

    static int num(Map<String, Object> m, String key, int def, int min, int max) {
        Object v = m.get(key);
        if (v == null) return def;
        if (!(v instanceof Json.Num n)) throw new IllegalArgumentException("Field '" + key + "' must be a number.");
        double d;
        try { d = Double.parseDouble(n.raw()); } catch (NumberFormatException e) { throw new IllegalArgumentException("Field '" + key + "' must be a number."); }
        if (d < min || d > max) throw new IllegalArgumentException("Field '" + key + "' must be between " + min + " and " + max + ".");
        return (int) Math.round(d);
    }

    static boolean bool(Map<String, Object> m, String key, boolean def) {
        Object v = m.get(key);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        throw new IllegalArgumentException("Field '" + key + "' must be true or false.");
    }
    }

    // ------------------------------------------------------------------ Edit distances & set similarities (checkpoint() once per row)

    static final class Edit {
        static double normSim(int dist, int max) { return max == 0 ? 1.0 : 1.0 - (double) dist / max; }

        static int levenshtein(String a, String b) {
            int n = a.length(), m = b.length();
            if (n == 0) return m;
            if (m == 0) return n;
            int[] prev = new int[m + 1], cur = new int[m + 1];
            for (int j = 0; j <= m; j++) prev[j] = j;
            for (int i = 1; i <= n; i++) {
                Template.checkpoint();
                cur[0] = i;
                char ca = a.charAt(i - 1);
                for (int j = 1; j <= m; j++) {
                    int cost = ca == b.charAt(j - 1) ? 0 : 1;
                    cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                }
                int[] t = prev; prev = cur; cur = t;
            }
            return prev[m];
        }

        /** Optimal string alignment (restricted Damerau), with three rolling rows instead of the full matrix. */
        static int osa(String a, String b) {
            int n = a.length(), m = b.length();
            int[] pp = new int[m + 1], prev = new int[m + 1], cur = new int[m + 1];
            for (int j = 0; j <= m; j++) prev[j] = j;
            for (int i = 1; i <= n; i++) {
                Template.checkpoint();
                cur[0] = i;
                for (int j = 1; j <= m; j++) {
                    int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                    cur[j] = Math.min(Math.min(prev[j] + 1, cur[j - 1] + 1), prev[j - 1] + cost);
                    if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) cur[j] = Math.min(cur[j], pp[j - 2] + 1);
                }
                int[] t = pp; pp = prev; prev = cur; cur = t;
            }
            return prev[m];
        }

        /** Unrestricted Damerau-Levenshtein (Lowrance-Wagner). */
        static int damerau(String a, String b) {
            int n = a.length(), m = b.length();
            int maxDist = n + m;
            Map<Character, Integer> da = new HashMap<>();
            int[][] d = new int[n + 2][m + 2];
            d[0][0] = maxDist;
            for (int i = 0; i <= n; i++) { d[i + 1][0] = maxDist; d[i + 1][1] = i; }
            for (int j = 0; j <= m; j++) { d[0][j + 1] = maxDist; d[1][j + 1] = j; }
            for (int i = 1; i <= n; i++) {
                Template.checkpoint();
                int db = 0;
                for (int j = 1; j <= m; j++) {
                    int i1 = da.getOrDefault(b.charAt(j - 1), 0), j1 = db;
                    int cost = 1;
                    if (a.charAt(i - 1) == b.charAt(j - 1)) { cost = 0; db = j; }
                    d[i + 1][j + 1] = Math.min(Math.min(d[i][j] + cost, d[i + 1][j] + 1), Math.min(d[i][j + 1] + 1, d[i1][j1] + (i - i1 - 1) + 1 + (j - j1 - 1)));
                }
                da.put(a.charAt(i - 1), i);
            }
            return d[n + 1][m + 1];
        }

        static int hamming(String a, String b) {
            int d = 0;
            for (int i = 0; i < a.length(); i++) if (a.charAt(i) != b.charAt(i)) d++;
            return d;
        }

        static int lcsSeq(String a, String b) {
            int n = a.length(), m = b.length();
            int[] prev = new int[m + 1], cur = new int[m + 1];
            for (int i = 1; i <= n; i++) {
                char ca = a.charAt(i - 1);
                for (int j = 1; j <= m; j++) cur[j] = ca == b.charAt(j - 1) ? prev[j - 1] + 1 : Math.max(prev[j], cur[j - 1]);
                int[] t = prev; prev = cur; cur = t;
                Template.checkpoint();
                Arrays.fill(cur, 0);
            }
            return prev[m];
        }

        static String longestCommonSubstring(String a, String b) {
            int n = a.length(), m = b.length(), best = 0, end = 0;
            int[] prev = new int[m + 1], cur = new int[m + 1];
            for (int i = 1; i <= n; i++) {
                for (int j = 1; j <= m; j++) {
                    cur[j] = a.charAt(i - 1) == b.charAt(j - 1) ? prev[j - 1] + 1 : 0;
                    if (cur[j] > best) { best = cur[j]; end = i; }
                }
                int[] t = prev; prev = cur; cur = t;
                Template.checkpoint();
            }
            return a.substring(end - best, end);
        }

        static double jaro(String a, String b) {
            int n = a.length(), m = b.length();
            if (n == 0 && m == 0) return 1;
            if (n == 0 || m == 0) return 0;
            int range = Math.max(0, Math.max(n, m) / 2 - 1);
            boolean[] ma = new boolean[n], mb = new boolean[m];
            int matches = 0;
            for (int i = 0; i < n; i++) {
                Template.checkpoint();
                int lo = Math.max(0, i - range), hi = Math.min(m - 1, i + range);
                for (int j = lo; j <= hi; j++) {
                    if (!mb[j] && a.charAt(i) == b.charAt(j)) { ma[i] = mb[j] = true; matches++; break; }
                }
            }
            if (matches == 0) return 0;
            int t = 0, k = 0;
            for (int i = 0; i < n; i++) {
                if (!ma[i]) continue;
                while (!mb[k]) k++;
                if (a.charAt(i) != b.charAt(k)) t++;
                k++;
            }
            double mm = matches;
            return (mm / n + mm / m + (mm - t / 2) / mm) / 3.0;   // t/2 floored, as in the reference implementations
        }

        static double jaroWinkler(String a, String b) {
            double j = jaro(a, b);
            if (j <= 0.7) return j;
            int p = 0;
            while (p < Math.min(4, Math.min(a.length(), b.length())) && a.charAt(p) == b.charAt(p)) p++;
            return j + p * 0.1 * (1 - j);
        }

        /** Sørensen–Dice over character bigrams of the whitespace-free strings (the "string-similarity" metric). */
        static double dice(String a, String b) {
            String x = a.replaceAll("\\s+", ""), y = b.replaceAll("\\s+", "");
            if (x.equals(y)) return 1;
            if (x.length() < 2 || y.length() < 2) return 0;
            Map<String, Integer> bg = new HashMap<>();
            for (int i = 0; i < x.length() - 1; i++) bg.merge(x.substring(i, i + 2), 1, Integer::sum);
            int inter = 0;
            for (int i = 0; i < y.length() - 1; i++) {
                String g = y.substring(i, i + 2);
                Integer c = bg.get(g);
                if (c != null && c > 0) { bg.put(g, c - 1); inter++; }
            }
            return 2.0 * inter / (x.length() + y.length() - 2);
        }

        static double jaccardTokens(String a, String b) {
            TreeSet<String> x = new TreeSet<>(Arrays.asList(a.split("\\s+"))), y = new TreeSet<>(Arrays.asList(b.split("\\s+")));
            x.remove("");
            y.remove("");
            if (x.isEmpty() && y.isEmpty()) return 1;
            TreeSet<String> inter = new TreeSet<>(x);
            inter.retainAll(y);
            TreeSet<String> union = new TreeSet<>(x);
            union.addAll(y);
            return (double) inter.size() / union.size();
        }

        static double cosineTokens(String a, String b) {
            Map<String, Integer> x = new HashMap<>(), y = new HashMap<>();
            for (String t : a.split("\\s+")) if (!t.isEmpty()) x.merge(t, 1, Integer::sum);
            for (String t : b.split("\\s+")) if (!t.isEmpty()) y.merge(t, 1, Integer::sum);
            if (x.isEmpty() && y.isEmpty()) return 1;
            double dot = 0, nx = 0, ny = 0;
            for (Map.Entry<String, Integer> e : x.entrySet()) { nx += e.getValue() * e.getValue(); Integer o = y.get(e.getKey()); if (o != null) dot += e.getValue() * o; }
            for (int v : y.values()) ny += v * v;
            return nx == 0 || ny == 0 ? 0 : dot / Math.sqrt(nx * ny);
        }
    }

    // ------------------------------------------------------------------ RapidFuzz-compatible fuzz scores (0-100)

    static final class Fuzz {
        static double ratio(String a, String b) {
            int total = a.length() + b.length();
            if (total == 0) return 100;
            return 100.0 * 2 * Edit.lcsSeq(a, b) / total;
        }

        static double partialRatio(String a, String b) {
            if (a.isEmpty() && b.isEmpty()) return 100;
            if (a.isEmpty() || b.isEmpty()) return 0;
            double r = partialOneWay(a.length() <= b.length() ? a : b, a.length() <= b.length() ? b : a);
            if (a.length() == b.length()) r = Math.max(r, partialOneWay(b, a));
            return r;
        }

        private static double partialOneWay(String shorter, String longer) {
            int ls = shorter.length(), ll = longer.length();
            double best = 0;
            for (int i = -(ls - 1); i < ll; i++) {
                int s = Math.max(0, i), e = Math.min(ll, i + ls);
                if (e <= s) continue;
                Template.checkpoint();
                String window = longer.substring(s, e);
                double r = ratio(shorter, window);
                if (r > best) { best = r; if (best == 100) return 100; }
            }
            return best;
        }

        private static List<String> split(String s) {
            List<String> out = new ArrayList<>();
            for (String t : s.split("\\s+")) if (!t.isEmpty()) out.add(t);
            return out;
        }

        private static String sortedJoin(Collection<String> c) {
            List<String> l = new ArrayList<>(c);
            java.util.Collections.sort(l);
            return String.join(" ", l);
        }

        static double tokenSortRatio(String a, String b) { return ratio(sortedJoin(split(a)), sortedJoin(split(b))); }

        static double tokenSetRatio(String a, String b) {
            TreeSet<String> ta = new TreeSet<>(split(a)), tb = new TreeSet<>(split(b));
            if (ta.isEmpty() || tb.isEmpty()) return 0;
            TreeSet<String> inter = new TreeSet<>(ta);
            inter.retainAll(tb);
            TreeSet<String> dab = new TreeSet<>(ta), dba = new TreeSet<>(tb);
            dab.removeAll(tb);
            dba.removeAll(ta);
            if (!inter.isEmpty() && (dab.isEmpty() || dba.isEmpty())) return 100;
            String sect = String.join(" ", inter), ab = String.join(" ", dab), ba = String.join(" ", dba);
            String t1 = sect.isEmpty() ? ab : sect + " " + ab, t2 = sect.isEmpty() ? ba : sect + " " + ba;
            double r = ratio(t1, t2);
            if (!sect.isEmpty()) r = Math.max(r, Math.max(ratio(sect, t1), ratio(sect, t2)));
            return r;
        }

        static double partialTokenRatio(String a, String b) {
            List<String> sa = split(a), sb = split(b);
            TreeSet<String> ta = new TreeSet<>(sa), tb = new TreeSet<>(sb);
            if (ta.isEmpty() && tb.isEmpty()) return 100;
            if (ta.isEmpty() || tb.isEmpty()) return 0;
            TreeSet<String> inter = new TreeSet<>(ta);
            inter.retainAll(tb);
            if (!inter.isEmpty()) return 100;
            double r = partialRatio(sortedJoin(sa), sortedJoin(sb));
            TreeSet<String> dab = new TreeSet<>(ta), dba = new TreeSet<>(tb);
            dab.removeAll(tb);
            dba.removeAll(ta);
            if (sa.size() == dab.size() && sb.size() == dba.size()) return r;
            return Math.max(r, partialRatio(String.join(" ", dab), String.join(" ", dba)));
        }

        static double wRatio(String a, String b) {
            if (a.isEmpty() || b.isEmpty()) return 0;
            double unbase = 0.95;
            int la = a.length(), lb = b.length();
            double lenRatio = la > lb ? (double) la / lb : (double) lb / la;
            double end = ratio(a, b);
            if (lenRatio < 1.5) return Math.max(end, Math.max(tokenSortRatio(a, b), tokenSetRatio(a, b)) * unbase);
            double partialScale = lenRatio <= 8.0 ? 0.9 : 0.6;
            end = Math.max(end, partialRatio(a, b) * partialScale);
            return Math.max(end, partialTokenRatio(a, b) * unbase * partialScale);
        }
    }
}
