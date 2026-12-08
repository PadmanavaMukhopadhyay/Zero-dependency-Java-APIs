package tech.apifoundry;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * XLSX to JSON, HEAVY lane. The zip reader, XML tokenizer, date-style detection and number cleaning are
 * ported from SheetForge; values only, nothing is evaluated, and the tokenizer has no DOCTYPE support (no XXE).
 */
public final class XlsxToJson extends Template {

    static final int MAX_BODY_BYTES = 5 * 1024 * 1024;
    static final long MAX_INFLATED = 30L * 1024 * 1024;
    static final int MAX_ENTRIES = 1_000;
    static final int MAX_ROWS = 50_000;
    static final long MAX_CELLS = 500_000L;
    static final int MAX_COL = 16_383;                                   // XFD
    private static final long MAX_STORED_CELLS = MAX_CELLS + MAX_COL + 1;  // memory guard while parsing (data + header row)
    private static final int MAX_NUMBER_CHARS = 64;                      // longer numeric text is kept as a string
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final List<String> ORIENTS = List.of("records", "rows", "columns");
    private static final Pattern JSON_NUMBER = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");

    public XlsxToJson(Set<String> hosts, String secret) {
        super(new Config("xlsx", Main.VERSION, hosts, secret, MAX_BODY_BYTES, 0, 3));
        route(Set.of("POST"), "/convert", Lane.HEAVY, TIMEOUT, XlsxToJson::convert);
        route(Set.of("POST"), "/inspect", Lane.HEAVY, TIMEOUT, XlsxToJson::inspect);
    }

    // ------------------------------------------------------------------ Data model

    /** Cell values: null, String, Num (exact number text, already valid JSON), Boolean, LocalDate, LocalDateTime. */
    record Num(String raw) {}

    record SheetRef(String name, String relId, boolean hidden, int index) {}

    static final class Table {
        final String name;
        final boolean hidden;
        final List<String> columns = new ArrayList<>();
        final List<List<Object>> rows = new ArrayList<>();

        Table(String name, boolean hidden) {
            this.name = name;
            this.hidden = hidden;
        }
    }

    // ------------------------------------------------------------------ POST /convert, POST /inspect

    static Reply convert(Ctx c) {
        byte[] data = input(c);
        boolean header = c.boolParam("header", true);
        String orient = c.query().getOrDefault("orient", "records").toLowerCase(Locale.ROOT);
        if (!ORIENTS.contains(orient)) throw new IllegalArgumentException("Parameter 'orient' must be records, rows or columns.");
        String sheet = c.query().get("sheet");
        Reader wb = Reader.open(data);
        List<SheetRef> refs = select(wb.sheets(), sheet, false);
        Object out;
        long rowCount = 0;
        if (sheet != null && sheet.equalsIgnoreCase("all")) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (SheetRef r : refs) {
                Table t = wb.read(r, header);
                rowCount += t.rows.size();
                m.put(t.name, toJson(t, orient));
            }
            out = m;
        } else {
            Table t = wb.read(refs.get(0), header);
            rowCount = t.rows.size();
            out = toJson(t, orient);
        }
        return Reply.json(200, out).with("X-Source-Format", "xlsx").with("X-Row-Count", String.valueOf(rowCount));
    }

    /** All sheets by default; {@code ?sheet=} narrows it to one (or {@code all}). */
    static Reply inspect(Ctx c) {
        byte[] data = input(c);
        boolean header = c.boolParam("header", true);
        Reader wb = Reader.open(data);
        List<SheetRef> refs = select(wb.sheets(), c.query().get("sheet"), true);
        List<Object> sheets = new ArrayList<>();
        for (SheetRef r : refs) sheets.add(describe(wb.read(r, header)));
        return Reply.json(200, Json.obj("format", "xlsx", "sheetCount", sheets.size(), "sheets", sheets));
    }

    private static Map<String, Object> describe(Table t) {
        List<Object> cols = new ArrayList<>();
        for (int ci = 0; ci < t.columns.size(); ci++) {
            Template.checkpoint();
            Map<String, Integer> types = new LinkedHashMap<>();
            int nulls = 0;
            Set<String> distinct = new HashSet<>();
            for (List<Object> r : t.rows) {
                Object v = ci < r.size() ? r.get(ci) : null;
                if (v == null) { nulls++; continue; }
                types.merge(typeName(v), 1, Integer::sum);
                if (distinct.size() < 10_001) distinct.add(String.valueOf(v instanceof Num n ? n.raw() : v));
            }
            String type = types.isEmpty() ? "empty" : types.size() == 1 ? types.keySet().iterator().next() : "mixed";
            cols.add(Json.obj("name", t.columns.get(ci), "type", type, "types", types, "nulls", nulls,
                    "distinct", distinct.size() > 10_000 ? ">10000" : distinct.size()));
        }
        return Json.obj("name", t.name, "hidden", t.hidden, "rows", t.rows.size(), "columns", cols, "sample", records(t, 5));
    }

    static String typeName(Object v) {
        if (v instanceof Num n) return n.raw().matches("-?\\d+") ? "integer" : "number";
        if (v instanceof Boolean) return "boolean";
        if (v instanceof LocalDate) return "date";
        if (v instanceof LocalDateTime) return "datetime";
        return "string";
    }

    /** The .xlsx bytes: the raw body, or the first file part of a multipart/form-data body. */
    static byte[] input(Ctx c) {
        byte[] d = c.body();
        if (d.length == 0) throw new IllegalArgumentException("Request body is empty. POST an .xlsx file (raw body or multipart/form-data).");
        if (Multipart.looksLike(d)) {
            Multipart.Part p = Multipart.firstFilePart(d, Multipart.boundary(d));
            if (p == null) throw new IllegalArgumentException("No file part found in the multipart body.");
            d = p.data();
            if (d.length == 0) throw new IllegalArgumentException("The uploaded file is empty.");
        }
        if (d.length >= 2 && (d[0] & 0xFF) == 0xD0 && (d[1] & 0xFF) == 0xCF) {
            throw new ApiError(415, "Legacy .xls (BIFF) files are not supported; save the workbook as .xlsx.");
        }
        if (d.length < 4 || d[0] != 'P' || d[1] != 'K' || d[2] != 3 || d[3] != 4) {
            throw new ApiError(415, "Body is not an .xlsx file (expected a zip archive).");
        }
        return d;
    }

    /** Default: the first sheet (or all of them when {@code defaultAll}). Name (case-insensitive), 1-based index, or all. */
    static List<SheetRef> select(List<SheetRef> all, String sheet, boolean defaultAll) {
        if (all.isEmpty()) throw new ApiError(422, "The workbook has no sheets.");
        if (sheet == null || sheet.isBlank()) return defaultAll ? all : List.of(all.get(0));
        if (sheet.equalsIgnoreCase("all")) return all;
        for (SheetRef r : all) if (r.name().equalsIgnoreCase(sheet)) return List.of(r);
        try {
            int idx = Integer.parseInt(sheet.trim());
            if (idx >= 1 && idx <= all.size()) return List.of(all.get(idx - 1));
        } catch (NumberFormatException ignored) {
            // not an index: fall through to the error below
        }
        List<String> names = new ArrayList<>();
        for (SheetRef r : all) names.add(r.name());
        throw new IllegalArgumentException("Sheet '" + sheet + "' not found. Available: " + String.join(", ", names) + " (or a 1-based index, or 'all').");
    }

    // ------------------------------------------------------------------ Table → JSON (SheetForge JsonTable.toJson)

    static Object toJson(Table t, String orient) {
        return switch (orient) {
            case "rows" -> {
                List<Object> rows = new ArrayList<>(t.rows.size());
                for (List<Object> r : t.rows) {
                    List<Object> row = new ArrayList<>(r.size());
                    for (Object v : r) row.add(jv(v));
                    rows.add(row);
                }
                yield Json.obj("columns", t.columns, "rows", rows);
            }
            case "columns" -> {
                Map<String, Object> m = new LinkedHashMap<>();
                for (int ci = 0; ci < t.columns.size(); ci++) {
                    List<Object> col = new ArrayList<>(t.rows.size());
                    for (List<Object> r : t.rows) col.add(jv(ci < r.size() ? r.get(ci) : null));
                    m.put(t.columns.get(ci), col);
                }
                yield m;
            }
            default -> records(t, t.rows.size());
        };
    }

    private static List<Object> records(Table t, int limit) {
        List<Object> recs = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, t.rows.size()); i++) {
            List<Object> r = t.rows.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            for (int ci = 0; ci < t.columns.size(); ci++) m.put(t.columns.get(ci), jv(ci < r.size() ? r.get(ci) : null));
            recs.add(m);
        }
        return recs;
    }

    /** Num becomes a raw JSON number (its text was validated when the cell was read); dates become ISO strings. */
    private static Object jv(Object v) {
        if (v instanceof Num n) return new Json.Raw(n.raw());
        if (v instanceof LocalDate || v instanceof LocalDateTime) return v.toString();
        return v;
    }

    static String cellText(Object v) {
        if (v == null) return "";
        if (v instanceof Num n) return n.raw();
        return v.toString();
    }

    /** Blank headers become columnN; repeats get _2, _3, ... Linear: each base name remembers its next suffix. */
    static List<String> uniqueHeaders(List<String> raw) {
        List<String> out = new ArrayList<>(raw.size());
        Set<String> seen = new HashSet<>();
        Map<String, Integer> nextSuffix = new HashMap<>();
        for (int i = 0; i < raw.size(); i++) {
            String h = raw.get(i) == null ? "" : raw.get(i).strip();
            if (h.isEmpty()) h = "column" + (i + 1);
            String name = h;
            if (!seen.add(name)) {
                int k = nextSuffix.getOrDefault(h, 2);
                do { name = h + "_" + k++; } while (!seen.add(name));
                nextSuffix.put(h, k);
            }
            out.add(name);
        }
        return out;
    }

    static ApiError malformed() { return new ApiError(422, "Malformed workbook (invalid XML content)."); }

    private static ApiError tooManyRows(String sheet) {
        return new ApiError(413, "Sheet '" + sheet + "' has more than " + MAX_ROWS + " rows.");
    }

    private static ApiError tooManyCells(String sheet) {
        return new ApiError(413, "Sheet '" + sheet + "' has more than " + MAX_CELLS + " cells.");
    }

    private static String utf8(byte[] b) { return new String(b, StandardCharsets.UTF_8); }

    // ------------------------------------------------------------------ XLSX reader (SheetForge Xlsx, with the caps defined above)

    static final class Reader {
        private static final LocalDate EPOCH_1900 = LocalDate.of(1899, 12, 30), EPOCH_1904 = LocalDate.of(1904, 1, 1);

        private final Map<String, byte[]> files;
        private final List<SheetRef> sheets;
        private final Map<String, String> rels;
        private final List<String> shared;
        private final Set<Integer> dateStyles;
        private final boolean date1904;

        private Reader(Map<String, byte[]> files, List<SheetRef> sheets, Map<String, String> rels, List<String> shared,
                       Set<Integer> dateStyles, boolean date1904) {
            this.files = files;
            this.sheets = sheets;
            this.rels = rels;
            this.shared = shared;
            this.dateStyles = dateStyles;
            this.date1904 = date1904;
        }

        List<SheetRef> sheets() { return sheets; }

        /** Unzips with caps and reads the workbook, its relationships, the shared strings and the date styles. */
        static Reader open(byte[] data) {
            Map<String, byte[]> files = unzip(data);
            try {
                List<SheetRef> sheets = new ArrayList<>();
                boolean[] d1904 = {false};
                Xml.parse(utf8(files.get("xl/workbook.xml")), (tag, attrs, unused) -> {
                    if (tag.equals("sheet")) {
                        String name = attrs.get("name");
                        boolean hidden = !"visible".equals(attrs.getOrDefault("state", "visible"));
                        sheets.add(new SheetRef(name == null ? "Sheet" + (sheets.size() + 1) : name, attr(attrs, "id"), hidden, sheets.size() + 1));
                    }
                    if (tag.equals("workbookPr") && ("1".equals(attrs.get("date1904")) || "true".equals(attrs.get("date1904")))) d1904[0] = true;
                });
                Map<String, String> rels = new HashMap<>();
                byte[] relBytes = files.get("xl/_rels/workbook.xml.rels");
                if (relBytes != null) Xml.parse(utf8(relBytes), (tag, attrs, unused) -> {
                    String target = attrs.get("Target");
                    if (tag.equals("Relationship") && target != null && attrs.get("Id") != null) {
                        if (target.startsWith("/")) target = target.substring(1);
                        else if (!target.startsWith("xl/")) target = "xl/" + target;
                        rels.put(attrs.get("Id"), target.replace("/./", "/"));
                    }
                });
                List<String> shared = new ArrayList<>();
                byte[] ss = files.get("xl/sharedStrings.xml");
                if (ss != null) {
                    StringBuilder cur = new StringBuilder();
                    boolean[] inSi = {false}, inT = {false}, inRph = {false};
                    Xml.parseEvents(utf8(ss), new Xml.Handler() {
                        public void start(String tag, Map<String, String> a) {
                            if (tag.equals("si")) { inSi[0] = true; cur.setLength(0); }
                            if (tag.equals("t")) inT[0] = true;
                            if (tag.equals("rPh")) inRph[0] = true;
                        }

                        public void end(String tag) {
                            if (tag.equals("si")) { shared.add(cur.toString()); inSi[0] = false; Template.checkpoint(); }
                            if (tag.equals("t")) inT[0] = false;
                            if (tag.equals("rPh")) inRph[0] = false;
                        }

                        public void text(String t) { if (inSi[0] && inT[0] && !inRph[0]) cur.append(t); }   // rich-text runs joined, phonetic text ignored
                    });
                }
                return new Reader(files, List.copyOf(sheets), rels, shared, dateStyles(files.get("xl/styles.xml")), d1904[0]);
            } catch (NumberFormatException e) {
                throw malformed();
            }
        }

        /** Every entry counts against the inflation cap, including the ones that are skipped; duplicates are rejected. */
        static Map<String, byte[]> unzip(byte[] data) {
            Map<String, byte[]> files = new HashMap<>();
            Set<String> names = new HashSet<>();
            long total = 0;
            int entries = 0;
            try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(data))) {
                ZipEntry e;
                byte[] buf = new byte[65536];
                while ((e = zin.getNextEntry()) != null) {
                    if (++entries > MAX_ENTRIES) throw new ApiError(422, "XLSX has too many parts (more than " + MAX_ENTRIES + ").");
                    String name = e.getName().replace('\\', '/');
                    if (name.startsWith("/")) name = name.substring(1);
                    if (!names.add(name)) throw new ApiError(422, "XLSX has duplicate part names.");
                    ByteArrayOutputStream out = keep(name) ? new ByteArrayOutputStream() : null;
                    int n;
                    while ((n = zin.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_INFLATED) throw new ApiError(413, "XLSX expands to more than " + (MAX_INFLATED >> 20) + " MB.");
                        if (out != null) out.write(buf, 0, n);
                        Template.checkpoint();
                    }
                    if (out != null) files.put(name, out.toByteArray());
                }
            } catch (IOException | IllegalArgumentException e) {
                throw new ApiError(422, "Not a valid XLSX file (the zip archive is corrupt).");
            }
            if (!files.containsKey("xl/workbook.xml")) {
                throw new ApiError(422, "Not an XLSX workbook (xl/workbook.xml missing). .xlsm/.ods/.numbers are not supported.");
            }
            return files;
        }

        private static boolean keep(String name) {
            return name.equals("xl/workbook.xml") || name.equals("xl/_rels/workbook.xml.rels") || name.equals("xl/sharedStrings.xml")
                    || name.equals("xl/styles.xml") || (name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml"));
        }

        /** One sheet as a table. A sheet whose part is missing (a chart sheet, say) comes back empty. */
        Table read(SheetRef ref, boolean header) {
            Table t = new Table(ref.name(), ref.hidden());
            byte[] xml = files.get(rels.getOrDefault(ref.relId(), "xl/worksheets/sheet" + ref.index() + ".xml"));
            if (xml == null) return t;
            try {
                SheetParser p = new SheetParser(ref.name(), shared, dateStyles, date1904);
                Xml.parseEvents(utf8(xml), p);
                build(t, p, header);
                return t;
            } catch (NumberFormatException e) {
                throw malformed();
            }
        }

        /** Header row, leading/trailing empty rows dropped, then the row and cell caps — before any padding. */
        private static void build(Table t, SheetParser p, boolean header) {
            List<List<Object>> grid = p.grid;
            int start = 0;
            while (start < grid.size() && isEmpty(grid.get(start))) start++;
            List<String> head = new ArrayList<>();
            if (header && start < grid.size()) {
                for (Object o : grid.get(start)) head.add(o == null ? "" : cellText(o));
                start++;
            }
            while (head.size() < p.width) head.add(header ? "" : "column" + (head.size() + 1));
            int end = grid.size();
            while (end > start && isEmpty(grid.get(end - 1))) end--;
            int rows = end - start, cols = head.size();
            if (rows > MAX_ROWS) throw tooManyRows(t.name);
            if ((long) rows * cols > MAX_CELLS) throw tooManyCells(t.name);
            t.columns.addAll(uniqueHeaders(head));
            for (int i = start; i < end; i++) {
                List<Object> r = new ArrayList<>(cols);
                r.addAll(grid.get(i));
                while (r.size() < cols) r.add(null);
                t.rows.add(r);
            }
        }

        private static boolean isEmpty(List<Object> row) {
            for (Object o : row) if (o != null) return false;
            return true;
        }

        private static String attr(Map<String, String> attrs, String local) {
            for (Map.Entry<String, String> e : attrs.entrySet()) if (e.getKey().equals(local) || e.getKey().endsWith(":" + local)) return e.getValue();
            return null;
        }

        private static Set<Integer> dateStyles(byte[] styles) {
            Set<Integer> out = new HashSet<>();
            if (styles == null) return out;
            Map<Integer, String> custom = new HashMap<>();
            List<Integer> xfFmts = new ArrayList<>();
            boolean[] inCellXfs = {false};
            Xml.parseEvents(new String(styles, StandardCharsets.UTF_8), new Xml.Handler() {
                public void start(String tag, Map<String, String> a) {
                    if (tag.equals("numFmt")) custom.put(Integer.parseInt(a.getOrDefault("numFmtId", "0")), a.getOrDefault("formatCode", ""));
                    if (tag.equals("cellXfs")) inCellXfs[0] = true;
                    if (tag.equals("xf") && inCellXfs[0]) xfFmts.add(Integer.parseInt(a.getOrDefault("numFmtId", "0")));
                }
                public void end(String tag) { if (tag.equals("cellXfs")) inCellXfs[0] = false; }
                public void text(String t) { }
            });
            for (int i = 0; i < xfFmts.size(); i++) {
                int f = xfFmts.get(i);
                boolean date = (f >= 14 && f <= 22) || (f >= 45 && f <= 47) || (f >= 27 && f <= 36) || (f >= 50 && f <= 58);
                if (!date && custom.containsKey(f)) {
                    String code = custom.get(f).replaceAll("\"[^\"]*\"", "").replaceAll("\\[[^\\]]*\\]", "").replaceAll("\\\\.", "").toLowerCase(Locale.ROOT);
                    date = code.matches(".*[dmyhs].*") && !code.matches(".*[0#?].*");
                }
                if (date) out.add(i);
            }
            return out;
        }

        /** Column index of a cell reference ("A1" is 0); anything past XFD returns MAX_COL + 1 instead of overflowing. */
        static int colIndex(String ref) {
            int c = 0;
            for (int i = 0; i < ref.length(); i++) {
                char ch = ref.charAt(i);
                if (ch < 'A' || ch > 'Z') break;
                c = c * 26 + (ch - 'A' + 1);
                if (c > MAX_COL + 1) return MAX_COL + 1;
            }
            return c - 1;
        }

        /** Excel stores binary doubles; trim float noise like 0.30000000000000004 to 15 significant digits. */
        private static String cleanNumber(String n) {
            if (!n.contains(".") && !n.contains("E") && !n.contains("e")) return n;
            try {
                BigDecimal bd = new BigDecimal(n);
                BigDecimal r = bd.round(new java.math.MathContext(15)).stripTrailingZeros();
                String p = r.abs().compareTo(new BigDecimal("1e15")) < 0 && r.abs().compareTo(new BigDecimal("1e-6")) > 0 ? r.toPlainString() : r.toString();
                return p.equals("-0") ? "0" : p;
            } catch (NumberFormatException e) { return n; }
        }

        /** Event handler for one worksheet: builds the grid, checks the caps while parsing, checkpoint() per row. */
        private static final class SheetParser implements Xml.Handler {
            final List<List<Object>> grid = new ArrayList<>();
            int width;
            private long stored;
            private final String sheet;
            private final List<String> shared;
            private final Set<Integer> dateStyles;
            private final boolean d1904;
            private List<Object> row;
            private int col, style;
            private String type = "n";
            private final StringBuilder val = new StringBuilder();
            private boolean inV, inIs, inT;

            SheetParser(String sheet, List<String> shared, Set<Integer> dateStyles, boolean d1904) {
                this.sheet = sheet;
                this.shared = shared;
                this.dateStyles = dateStyles;
                this.d1904 = d1904;
            }

            @Override
            public void start(String tag, Map<String, String> a) {
                switch (tag) {
                    case "row" -> {
                        String rs = a.get("r");
                        int r = rs != null ? Integer.parseInt(rs.trim()) : grid.size() + 1;
                        if (r < 1) throw malformed();
                        if (r > MAX_ROWS + 1) throw tooManyRows(sheet);   // checked before the grid is padded
                        while (grid.size() < r - 1) grid.add(List.of());
                        row = new ArrayList<>();
                        col = 0;
                    }
                    case "c" -> {
                        if (row == null) row = new ArrayList<>();
                        String ref = a.get("r");
                        if (ref != null) {
                            int idx = colIndex(ref);
                            if (idx >= 0) col = idx;
                        }
                        if (col > MAX_COL) throw new ApiError(422, "Cell reference beyond column XFD.");
                        type = a.getOrDefault("t", "n");
                        style = Integer.parseInt(a.getOrDefault("s", "0").trim());
                        val.setLength(0);
                    }
                    case "v" -> inV = true;
                    case "is" -> inIs = true;
                    case "t" -> inT = true;
                    default -> { }
                }
            }

            @Override
            public void end(String tag) {
                switch (tag) {
                    case "v" -> inV = false;
                    case "is" -> inIs = false;
                    case "t" -> inT = false;
                    case "c" -> {
                        if (row == null) row = new ArrayList<>();
                        int pad = Math.max(0, col - row.size());
                        if (stored + pad + 1 > MAX_STORED_CELLS) throw tooManyCells(sheet);
                        stored += pad + 1;
                        while (row.size() < col) row.add(null);
                        row.add(convert(val.toString(), type, style));
                        col++;
                    }
                    case "row" -> {
                        if (row == null) row = new ArrayList<>();
                        grid.add(row);
                        if (grid.size() > MAX_ROWS + 1) throw tooManyRows(sheet);
                        width = Math.max(width, row.size());
                        row = null;
                        Template.checkpoint();
                    }
                    default -> { }
                }
            }

            @Override
            public void text(String t) { if (inV || (inIs && inT)) val.append(t); }

            private Object convert(String v, String t, int s) {
                if (v.isEmpty() && !t.equals("inlineStr") && !t.equals("str")) return null;
                return switch (t) {
                    case "s" -> {
                        int i = Integer.parseInt(v.trim());
                        yield i >= 0 && i < shared.size() ? shared.get(i) : null;
                    }
                    case "inlineStr", "str", "e", "d" -> v;   // t="d" (ISO date text) is returned as written
                    case "b" -> v.trim().equals("1") || v.trim().equalsIgnoreCase("true");
                    default -> number(v.trim(), s);
                };
            }

            private Object number(String n, int s) {
                if (n.length() > MAX_NUMBER_CHARS) return n;
                if (dateStyles.contains(s)) {
                    try {
                        BigDecimal bd = new BigDecimal(n);
                        long days = bd.longValue();
                        double frac = bd.doubleValue() - days;
                        if (!d1904 && days == 0 && bd.signum() >= 0) {
                            return LocalTime.ofSecondOfDay(Math.round(frac * 86400) % 86400).toString();   // serial below 1: time only
                        }
                        LocalDate base = (d1904 ? EPOCH_1904 : EPOCH_1900).plusDays(days);
                        if (Math.abs(frac) < 1e-9) return base;
                        return base.atStartOfDay().plusSeconds(Math.round(frac * 86400));
                    } catch (NumberFormatException ex) {
                        return n;
                    } catch (DateTimeException | ArithmeticException ex) {
                        // serial out of the date range: return it as a plain number below
                    }
                }
                String clean = cleanNumber(n);
                return JSON_NUMBER.matcher(clean).matches() ? new Num(clean) : n;   // never inject non-number text as raw JSON
            }
        }
    }

    // ------------------------------------------------------------------ Minimal XML tokenizer (SheetForge Xml: no DTDs, so no XXE)

    static final class Xml {
        interface Handler { void start(String tag, Map<String, String> attrs); void end(String tag); void text(String t); }
        interface Simple { void element(String tag, Map<String, String> attrs, String unused); }

        static void parse(String s, Simple h) {
            parseEvents(s, new Handler() {
                public void start(String tag, Map<String, String> a) { h.element(tag, a, null); }
                public void end(String tag) { }
                public void text(String t) { }
            });
        }

        private static String local(String qname) { int c = qname.indexOf(':'); return c < 0 ? qname : qname.substring(c + 1); }

        static void parseEvents(String s, Handler h) {
            int i = 0, n = s.length();
            while (i < n) {
                int lt = s.indexOf('<', i);
                if (lt < 0) { if (i < n) h.text(decode(s.substring(i))); break; }
                if (lt > i) h.text(decode(s.substring(i, lt)));
                if (s.startsWith("<?", lt)) { i = end(s, "?>", lt) + 2; continue; }
                if (s.startsWith("<!--", lt)) { i = end(s, "-->", lt) + 3; continue; }
                if (s.startsWith("<![CDATA[", lt)) { int e = end(s, "]]>", lt); h.text(s.substring(lt + 9, e)); i = e + 3; continue; }
                if (s.startsWith("<!", lt)) throw new ApiError(422, "XML DOCTYPE declarations are not allowed.");
                int gt = s.indexOf('>', lt);
                if (gt < 0) throw new ApiError(422, "Malformed XML (unclosed tag).");
                // handle '>' inside quoted attribute values
                int q = lt;
                char quote = 0;
                for (int k = lt + 1; k < n; k++) {
                    char ch = s.charAt(k);
                    if (quote != 0) { if (ch == quote) quote = 0; }
                    else if (ch == '"' || ch == '\'') quote = ch;
                    else if (ch == '>') { q = k; break; }
                }
                gt = q;
                String inner = s.substring(lt + 1, gt);
                if (inner.startsWith("/")) { h.end(local(inner.substring(1).strip())); i = gt + 1; continue; }
                boolean selfClose = inner.endsWith("/");
                if (selfClose) inner = inner.substring(0, inner.length() - 1);
                int sp = 0;
                while (sp < inner.length() && !Character.isWhitespace(inner.charAt(sp))) sp++;
                String tag = local(inner.substring(0, sp));
                Map<String, String> attrs = new HashMap<>();
                int k = sp;
                while (k < inner.length()) {
                    while (k < inner.length() && Character.isWhitespace(inner.charAt(k))) k++;
                    int eq = inner.indexOf('=', k);
                    if (eq < 0) break;
                    String an = inner.substring(k, eq).strip();
                    int vs = eq + 1;
                    while (vs < inner.length() && Character.isWhitespace(inner.charAt(vs))) vs++;
                    if (vs >= inner.length()) break;
                    char qc = inner.charAt(vs);
                    int ve = inner.indexOf(qc, vs + 1);
                    if (ve < 0) break;
                    String value = decode(inner.substring(vs + 1, ve));
                    attrs.put(an, value);
                    if (an.contains(":") && !an.startsWith("xmlns")) attrs.putIfAbsent(local(an), value);
                    k = ve + 1;
                }
                h.start(tag, attrs);
                if (selfClose) h.end(tag);
                i = gt + 1;
            }
        }

        private static int end(String s, String marker, int from) {
            int e = s.indexOf(marker, from);
            if (e < 0) throw new ApiError(422, "Malformed XML (unterminated " + marker + ").");
            return e;
        }

        static String decode(String t) {
            if (t.indexOf('&') < 0) return t;
            StringBuilder sb = new StringBuilder(t.length());
            for (int i = 0; i < t.length(); i++) {
                char ch = t.charAt(i);
                if (ch != '&') { sb.append(ch); continue; }
                int semi = t.indexOf(';', i);
                if (semi < 0 || semi - i > 10) { sb.append(ch); continue; }
                String ent = t.substring(i + 1, semi);
                switch (ent) {
                    case "amp" -> sb.append('&');
                    case "lt" -> sb.append('<');
                    case "gt" -> sb.append('>');
                    case "quot" -> sb.append('"');
                    case "apos" -> sb.append('\'');
                    default -> {
                        try {
                            if (ent.startsWith("#x")) sb.appendCodePoint(Integer.parseInt(ent.substring(2), 16));
                            else if (ent.startsWith("#")) sb.appendCodePoint(Integer.parseInt(ent.substring(1)));
                            else { sb.append('&').append(ent).append(';'); }
                        } catch (IllegalArgumentException e) { sb.append('&').append(ent).append(';'); }
                    }
                }
                i = semi;
            }
            return sb.toString();
        }
    }

    // ------------------------------------------------------------------ Multipart (SheetForge firstFilePart; boundary from the body's first line)

    static final class Multipart {
        record Part(String name, String filename, String contentType, byte[] data) {}

        static boolean looksLike(byte[] body) {
            return body.length > 2 && body[0] == '-' && body[1] == '-';
        }

        /** The boundary is the first line of the body without its leading "--" (Ctx carries no headers). */
        static String boundary(byte[] body) {
            int limit = Math.min(body.length, 2 + 200);
            int i = 2;
            while (i < limit && body[i] != '\r' && body[i] != '\n') i++;
            if (i >= limit) throw new IllegalArgumentException("Malformed multipart body (no boundary line).");
            String b = new String(body, 2, i - 2, StandardCharsets.ISO_8859_1).strip();
            if (b.isEmpty() || b.length() > 70) throw new IllegalArgumentException("Malformed multipart body (invalid boundary).");
            return b;
        }

    static Part firstFilePart(byte[] body, String boundary) {
        byte[] delim = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int pos = indexOf(body, delim, 0);
        Part firstAny = null;
        while (pos >= 0) {
            pos += delim.length;
            if (pos + 1 < body.length && body[pos] == '-' && body[pos + 1] == '-') break;
            if (pos + 1 < body.length && body[pos] == '\r' && body[pos + 1] == '\n') pos += 2;
            int he = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), pos);
            if (he < 0) break;
            String headers = new String(body, pos, he - pos, StandardCharsets.UTF_8);
            int ds = he + 4;
            int next = indexOf(body, ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1), ds);
            if (next < 0) throw new IllegalArgumentException("Multipart body is truncated (no closing boundary).");
            String name = null, filename = null, type = null;
            for (String h : headers.split("\r\n")) {
                String lower = h.toLowerCase(Locale.ROOT);
                if (lower.startsWith("content-disposition:")) {
                    for (String piece : h.split(";")) {
                        String t = piece.trim();
                        if (t.startsWith("name=")) name = t.substring(5).replace("\"", "");
                        if (t.startsWith("filename=")) filename = t.substring(9).replace("\"", "");
                    }
                } else if (lower.startsWith("content-type:")) type = h.substring(13).trim();
            }
            Part p = new Part(name, filename, type, java.util.Arrays.copyOfRange(body, ds, next));
            if (filename != null) return p;
            if (firstAny == null) firstAny = p;
            pos = next + 2;
        }
        return firstAny;
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
    }
}
