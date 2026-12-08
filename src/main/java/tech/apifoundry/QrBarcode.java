package tech.apifoundry;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * QR + Code 128, FAST lane. The encoders, renderers and font are ported from QrForge and BarcodeForge;
 * PNG is written by hand on java.util.zip (no ImageIO, no AWT), so the jlink image needs no java.desktop.
 */
public final class QrBarcode extends Template {

    static final int MAX_BODY_BYTES = 8 * 1024;
    static final int MAX_IMAGE_PX = 2048;
    static final long MAX_PIXELS = 4_194_304L;
    private static final List<String> QR_FORMATS = List.of("png", "svg", "base64", "matrix");
    private static final List<String> BARCODE_FORMATS = List.of("png", "svg", "base64");

    public QrBarcode(Set<String> hosts, String secret) {
        super(new Config("qr", Main.VERSION, hosts, secret, MAX_BODY_BYTES, 8, 0));
        Font.init();
        route(Set.of("GET", "POST"), "/qr", Lane.FAST, null, QrBarcode::qr);
        route(Set.of("GET", "POST"), "/code128", Lane.FAST, null, QrBarcode::code128);
    }

    // ------------------------------------------------------------------ GET|POST /qr

    static Reply qr(Ctx c) {
        String data = c.text("data");
        if (data.isEmpty()) throw new IllegalArgumentException("Parameter 'data' is required (or send it as the POST body).");
        Ecc ecc = parseEcc(c.query().getOrDefault("ecc", "M"));
        int scale = c.intParam("scale", 8, 1, 64);
        int margin = c.intParam("margin", 4, 0, 32);
        int fg = c.color("fg", "000000");
        int bg = c.color("bg", "ffffff");
        String format = c.query().getOrDefault("format", "png").toLowerCase(Locale.ROOT);
        if (!QR_FORMATS.contains(format)) throw new IllegalArgumentException("Parameter 'format' must be png, svg, base64 or matrix.");

        QrCode qr = QrCode.encode(data.getBytes(StandardCharsets.UTF_8), ecc);
        int px = (qr.size + 2 * margin) * scale;
        if (px > MAX_IMAGE_PX && (format.equals("png") || format.equals("base64"))) {
            throw new IllegalArgumentException("Rendered image would be " + px + "px; max is " + MAX_IMAGE_PX
                    + ". Lower 'scale' or use format=svg.");
        }
        return switch (format) {
            case "png" -> Reply.bytes("image/png", Png.qr(qr, scale, margin, fg, bg));
            case "svg" -> Reply.bytes("image/svg+xml; charset=utf-8", Svg.render(qr, margin, fg, bg).getBytes(StandardCharsets.UTF_8));
            case "base64" -> Reply.json(200, Json.obj("version", qr.version, "ecc", ecc.name(), "modules", qr.size, "pixels", px,
                    "mask", qr.mask, "dataUri", "data:image/png;base64," + Base64.getEncoder().encodeToString(Png.qr(qr, scale, margin, fg, bg))));
            default -> {
                List<String> rows = new ArrayList<>(qr.size);
                for (int y = 0; y < qr.size; y++) {
                    StringBuilder sb = new StringBuilder(qr.size);
                    for (int x = 0; x < qr.size; x++) sb.append(qr.get(x, y) ? '1' : '0');
                    rows.add(sb.toString());
                }
                yield Reply.json(200, Json.obj("version", qr.version, "ecc", ecc.name(), "modules", qr.size, "mask", qr.mask, "rows", rows));
            }
        };
    }

    private static Ecc parseEcc(String s) {
        return switch (s.toUpperCase(Locale.ROOT)) {
            case "L" -> Ecc.L;
            case "M" -> Ecc.M;
            case "Q" -> Ecc.Q;
            case "H" -> Ecc.H;
            default -> throw new IllegalArgumentException("Parameter 'ecc' must be L, M, Q or H.");
        };
    }

    // ------------------------------------------------------------------ GET|POST /code128

    static Reply code128(Ctx c) {
        String data = c.text("data");
        if (data.isEmpty()) throw new IllegalArgumentException("Parameter 'data' must not be empty.");
        String format = c.query().getOrDefault("format", "png").toLowerCase(Locale.ROOT);
        if (!BARCODE_FORMATS.contains(format)) throw new IllegalArgumentException("Parameter 'format' must be png, svg or base64.");
        int fg = c.color("fg", "000000");
        int bg = c.color("bg", "ffffff");
        int rotate = c.intParam("rotate", 0, 0, 270);
        if (rotate % 90 != 0) throw new IllegalArgumentException("Parameter 'rotate' must be 0, 90, 180 or 270.");

        boolean[] bars = Code128.encode(data);
        int scale = c.intParam("scale", 2, 1, 20);
        int height = c.intParam("height", 40 * scale, 5, 2000);
        int margin = c.intParam("margin", Code128.QUIET, 0, 50);
        boolean text = c.boolParam("text", true);
        int textSize = c.intParam("textSize", Math.max(10, 7 * scale + 2), 6, 200);

        // size check before anything is allocated
        int[] dims = Raster.dims(bars.length, scale, height, margin, text, textSize);
        long w = rotate % 180 == 0 ? dims[0] : dims[1], h = rotate % 180 == 0 ? dims[1] : dims[0];
        if (w > MAX_IMAGE_PX || h > MAX_IMAGE_PX || w * h > MAX_PIXELS) {
            throw new IllegalArgumentException("Rendered image would be " + w + "x" + h + " px; reduce 'scale' or 'height' (max "
                    + MAX_IMAGE_PX + " px per side, " + MAX_PIXELS + " pixels).");
        }
        Raster img = Raster.linear(bars, Code128.printable(data), scale, height, margin, text, textSize);
        Reply r = switch (format) {
            case "svg" -> Reply.bytes("image/svg+xml; charset=utf-8", img.svg(fg, bg, rotate).getBytes(StandardCharsets.UTF_8));
            case "base64" -> Reply.json(200, Json.obj("type", "code128", "text", data, "width", w, "height", h,
                    "dataUri", "data:image/png;base64," + Base64.getEncoder().encodeToString(img.png(fg, bg, rotate))));
            default -> Reply.bytes("image/png", img.png(fg, bg, rotate));
        };
        return r.with("X-Encoded-Text", asciiHeader(data));
    }

    private static String asciiHeader(String s) {
        StringBuilder sb = new StringBuilder();
        for (char ch : s.toCharArray()) sb.append(ch >= 0x20 && ch < 0x7F ? ch : '?');
        return sb.length() > 200 ? sb.substring(0, 200) : sb.toString();
    }

    // ------------------------------------------------------------------ QR encoder (QrForge, unchanged except checkpoint())

    enum Ecc {
        L(1, 0), M(0, 1), Q(3, 2), H(2, 3);
        final int formatBits;
        final int ordinalIdx;
        Ecc(int formatBits, int idx) { this.formatBits = formatBits; this.ordinalIdx = idx; }
    }

    static final class QrCode {
        // Tables indexed [eccIdx][version]; index 0 unused. From ISO/IEC 18004 Table 9.
        private static final byte[][] ECC_PER_BLOCK = {
            {-1,  7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30},
            {-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28},
            {-1, 13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30, 28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30},
            {-1, 17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28, 30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30},
        };
        private static final byte[][] NUM_BLOCKS = {
            {-1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25},
            {-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49},
            {-1, 1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20, 23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68},
            {-1, 1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25, 25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81},
        };
        private static final String ALNUM = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";

        final int version;
        final int size;
        final int mask;
        private final boolean[][] modules;     // [y][x], true = dark
        private final boolean[][] isFunction;

        private QrCode(int version, int size, int mask, boolean[][] modules, boolean[][] isFunction) {
            this.version = version; this.size = size; this.mask = mask; this.modules = modules; this.isFunction = isFunction;
        }

        boolean get(int x, int y) { return modules[y][x]; }

        static QrCode encode(byte[] data, Ecc ecc) {
            int mode = chooseMode(data);   // 1 = numeric, 2 = alphanumeric, 4 = byte
            int version = -1;
            int dataBitsNeeded = 0;
            for (int v = 1; v <= 40; v++) {
                int bits = 4 + charCountBits(mode, v) + payloadBits(mode, data.length);
                if (bits <= numDataCodewords(v, ecc) * 8) { version = v; dataBitsNeeded = bits; break; }
            }
            if (version == -1) throw new IllegalArgumentException("Data too long for a QR code at ECC level " + ecc
                    + " (" + data.length + " bytes). Try ecc=L or shorten the data.");

            BitBuffer bb = new BitBuffer();
            bb.append(mode, 4);
            bb.append(data.length, charCountBits(mode, version));
            appendPayload(bb, mode, data);
            int capacityBits = numDataCodewords(version, ecc) * 8;
            bb.append(0, Math.min(4, capacityBits - bb.length));
            bb.append(0, (8 - bb.length % 8) % 8);
            for (int pad = 0xEC; bb.length < capacityBits; pad ^= 0xEC ^ 0x11) bb.append(pad, 8);
            assert bb.length >= dataBitsNeeded;

            byte[] dataCodewords = bb.toBytes();
            byte[] allCodewords = addEccAndInterleave(dataCodewords, version, ecc);

            int size = version * 4 + 17;
            boolean[][] modules = new boolean[size][size];
            boolean[][] isFunction = new boolean[size][size];
            drawFunctionPatterns(modules, isFunction, version, size);
            drawCodewords(modules, isFunction, size, allCodewords);

            int bestMask = 0;
            long bestPenalty = Long.MAX_VALUE;
            for (int m = 0; m < 8; m++) {
                Template.checkpoint();
                applyMask(modules, isFunction, size, m);
                drawFormatBits(modules, isFunction, size, ecc, m);
                long p = penalty(modules, size);
                if (p < bestPenalty) { bestPenalty = p; bestMask = m; }
                applyMask(modules, isFunction, size, m);   // XOR undo
            }
            applyMask(modules, isFunction, size, bestMask);
            drawFormatBits(modules, isFunction, size, ecc, bestMask);
            return new QrCode(version, size, bestMask, modules, isFunction);
        }

        private static int chooseMode(byte[] data) {
            boolean numeric = true, alnum = true;
            for (byte b : data) {
                char c = (char) (b & 0xFF);
                if (c < '0' || c > '9') numeric = false;
                if (ALNUM.indexOf(c) < 0) alnum = false;
            }
            return numeric ? 1 : alnum ? 2 : 4;
        }

        private static int charCountBits(int mode, int v) {
            int band = v <= 9 ? 0 : v <= 26 ? 1 : 2;
            return switch (mode) {
                case 1 -> new int[]{10, 12, 14}[band];
                case 2 -> new int[]{9, 11, 13}[band];
                default -> new int[]{8, 16, 16}[band];
            };
        }

        private static int payloadBits(int mode, int n) {
            return switch (mode) {
                case 1 -> (n / 3) * 10 + (n % 3 == 0 ? 0 : n % 3 == 1 ? 4 : 7);
                case 2 -> (n / 2) * 11 + (n % 2) * 6;
                default -> n * 8;
            };
        }

        private static void appendPayload(BitBuffer bb, int mode, byte[] d) {
            switch (mode) {
                case 1 -> {
                    for (int i = 0; i < d.length; i += 3) {
                        int len = Math.min(3, d.length - i);
                        int val = Integer.parseInt(new String(d, i, len, StandardCharsets.US_ASCII));
                        bb.append(val, len * 3 + 1);
                    }
                }
                case 2 -> {
                    int i = 0;
                    for (; i + 1 < d.length; i += 2) {
                        bb.append(ALNUM.indexOf((char) d[i]) * 45 + ALNUM.indexOf((char) d[i + 1]), 11);
                    }
                    if (i < d.length) bb.append(ALNUM.indexOf((char) d[i]), 6);
                }
                default -> { for (byte b : d) bb.append(b & 0xFF, 8); }
            }
        }

        private static int numRawDataModules(int v) {
            int result = (16 * v + 128) * v + 64;
            if (v >= 2) {
                int numAlign = v / 7 + 2;
                result -= (25 * numAlign - 10) * numAlign - 55;
                if (v >= 7) result -= 36;
            }
            return result;
        }

        private static int numDataCodewords(int v, Ecc ecc) {
            return numRawDataModules(v) / 8 - ECC_PER_BLOCK[ecc.ordinalIdx][v] * NUM_BLOCKS[ecc.ordinalIdx][v];
        }

        private static byte[] addEccAndInterleave(byte[] data, int v, Ecc ecc) {
            int numBlocks = NUM_BLOCKS[ecc.ordinalIdx][v];
            int blockEccLen = ECC_PER_BLOCK[ecc.ordinalIdx][v];
            int rawCodewords = numRawDataModules(v) / 8;
            int numShortBlocks = numBlocks - rawCodewords % numBlocks;
            int shortBlockLen = rawCodewords / numBlocks;

            byte[] divisor = rsDivisor(blockEccLen);
            byte[][] blocks = new byte[numBlocks][];
            for (int i = 0, k = 0; i < numBlocks; i++) {
                int datLen = shortBlockLen - blockEccLen + (i < numShortBlocks ? 0 : 1);
                byte[] dat = Arrays.copyOfRange(data, k, k + datLen);
                k += datLen;
                byte[] eccBytes = rsRemainder(dat, divisor);
                byte[] block = new byte[shortBlockLen + 1];
                System.arraycopy(dat, 0, block, 0, datLen);
                // Short blocks get one dummy byte so all blocks align; it is skipped when interleaving.
                System.arraycopy(eccBytes, 0, block, block.length - blockEccLen, blockEccLen);
                blocks[i] = block;
            }
            byte[] result = new byte[rawCodewords];
            int pos = 0;
            for (int i = 0; i < blocks[0].length; i++) {
                for (int j = 0; j < blocks.length; j++) {
                    if (i != shortBlockLen - blockEccLen || j >= numShortBlocks) result[pos++] = blocks[j][i];
                }
            }
            return result;
        }

        private static byte[] rsDivisor(int degree) {
            byte[] result = new byte[degree];
            result[degree - 1] = 1;
            int root = 1;
            for (int i = 0; i < degree; i++) {
                for (int j = 0; j < result.length; j++) {
                    result[j] = (byte) gfMul(result[j] & 0xFF, root);
                    if (j + 1 < result.length) result[j] ^= result[j + 1];
                }
                root = gfMul(root, 0x02);
            }
            return result;
        }

        private static byte[] rsRemainder(byte[] data, byte[] divisor) {
            byte[] result = new byte[divisor.length];
            for (byte b : data) {
                int factor = (b ^ result[0]) & 0xFF;
                System.arraycopy(result, 1, result, 0, result.length - 1);
                result[result.length - 1] = 0;
                for (int i = 0; i < result.length; i++) result[i] ^= (byte) gfMul(divisor[i] & 0xFF, factor);
            }
            return result;
        }

        private static int gfMul(int x, int y) {
            int z = 0;
            for (int i = 7; i >= 0; i--) {
                z = (z << 1) ^ ((z >>> 7) * 0x11D);
                z ^= ((y >>> i) & 1) * x;
            }
            return z;
        }

        private static void set(boolean[][] m, boolean[][] f, int x, int y, boolean dark) {
            m[y][x] = dark;
            f[y][x] = true;
        }

        private static void drawFunctionPatterns(boolean[][] m, boolean[][] f, int v, int size) {
            for (int i = 0; i < size; i++) {
                set(m, f, 6, i, i % 2 == 0);
                set(m, f, i, 6, i % 2 == 0);
            }
            drawFinder(m, f, size, 3, 3);
            drawFinder(m, f, size, size - 4, 3);
            drawFinder(m, f, size, 3, size - 4);

            int[] align = alignmentPositions(v, size);
            int n = align.length;
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < n; j++) {
                    if ((i == 0 && j == 0) || (i == 0 && j == n - 1) || (i == n - 1 && j == 0)) continue;
                    for (int dy = -2; dy <= 2; dy++)
                        for (int dx = -2; dx <= 2; dx++)
                            set(m, f, align[i] + dx, align[j] + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
                }
            }
            // Reserve format areas (real bits drawn per mask later) and draw version info.
            drawFormatBitsRaw(m, f, size, 0);
            if (v >= 7) {
                int rem = v;
                for (int i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
                long bits = ((long) v << 12) | rem;
                for (int i = 0; i < 18; i++) {
                    boolean bit = ((bits >>> i) & 1) != 0;
                    int a = size - 11 + i % 3, b = i / 3;
                    set(m, f, a, b, bit);
                    set(m, f, b, a, bit);
                }
            }
        }

        private static void drawFinder(boolean[][] m, boolean[][] f, int size, int cx, int cy) {
            for (int dy = -4; dy <= 4; dy++) {
                for (int dx = -4; dx <= 4; dx++) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    int x = cx + dx, y = cy + dy;
                    if (x >= 0 && x < size && y >= 0 && y < size) set(m, f, x, y, dist != 2 && dist != 4);
                }
            }
        }

        private static int[] alignmentPositions(int v, int size) {
            if (v == 1) return new int[0];
            int numAlign = v / 7 + 2;
            int step = (v == 32) ? 26 : (v * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2) * 2;
            int[] result = new int[numAlign];
            result[0] = 6;
            for (int i = numAlign - 1, pos = size - 7; i >= 1; i--, pos -= step) result[i] = pos;
            return result;
        }

        private static void drawFormatBits(boolean[][] m, boolean[][] f, int size, Ecc ecc, int mask) {
            int data = ecc.formatBits << 3 | mask;
            int rem = data;
            for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
            drawFormatBitsRaw(m, f, size, ((data << 10) | rem) ^ 0x5412);
        }

        private static void drawFormatBitsRaw(boolean[][] m, boolean[][] f, int size, int bits) {
            for (int i = 0; i <= 5; i++) set(m, f, 8, i, bit(bits, i));
            set(m, f, 8, 7, bit(bits, 6));
            set(m, f, 8, 8, bit(bits, 7));
            set(m, f, 7, 8, bit(bits, 8));
            for (int i = 9; i < 15; i++) set(m, f, 14 - i, 8, bit(bits, i));
            for (int i = 0; i < 8; i++) set(m, f, size - 1 - i, 8, bit(bits, i));
            for (int i = 8; i < 15; i++) set(m, f, 8, size - 15 + i, bit(bits, i));
            set(m, f, 8, size - 8, true);   // always-dark module
        }

        private static boolean bit(int x, int i) { return ((x >>> i) & 1) != 0; }

        private static void drawCodewords(boolean[][] m, boolean[][] f, int size, byte[] data) {
            int i = 0;
            for (int right = size - 1; right >= 1; right -= 2) {
                if (right == 6) right = 5;
                for (int vert = 0; vert < size; vert++) {
                    for (int j = 0; j < 2; j++) {
                        int x = right - j;
                        boolean upward = ((right + 1) & 2) == 0;
                        int y = upward ? size - 1 - vert : vert;
                        if (!f[y][x] && i < data.length * 8) {
                            m[y][x] = bit(data[i >>> 3] & 0xFF, 7 - (i & 7));
                            i++;
                        }
                    }
                }
            }
        }

        private static void applyMask(boolean[][] m, boolean[][] f, int size, int mask) {
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    boolean invert = switch (mask) {
                        case 0 -> (x + y) % 2 == 0;
                        case 1 -> y % 2 == 0;
                        case 2 -> x % 3 == 0;
                        case 3 -> (x + y) % 3 == 0;
                        case 4 -> (x / 3 + y / 2) % 2 == 0;
                        case 5 -> x * y % 2 + x * y % 3 == 0;
                        case 6 -> (x * y % 2 + x * y % 3) % 2 == 0;
                        default -> ((x + y) % 2 + x * y % 3) % 2 == 0;
                    };
                    if (!f[y][x] && invert) m[y][x] = !m[y][x];
                }
            }
        }

        /** ISO 18004 §7.8.3 penalty rules N1–N4. Affects only mask choice (scan quality), never correctness. */
        private static long penalty(boolean[][] m, int size) {
            long p = 0;
            int dark = 0;
            for (int pass = 0; pass < 2; pass++) {
                for (int a = 0; a < size; a++) {
                    int run = 1;
                    for (int b = 1; b < size; b++) {
                        boolean cur = pass == 0 ? m[a][b] : m[b][a];
                        boolean prev = pass == 0 ? m[a][b - 1] : m[b - 1][a];
                        if (cur == prev) {
                            run++;
                        } else {
                            if (run >= 5) p += 3 + (run - 5);
                            run = 1;
                        }
                    }
                    if (run >= 5) p += 3 + (run - 5);
                    // N3: 1:1:3:1:1 finder-like pattern with 4 light modules on either side
                    for (int b = 0; b + 10 < size; b++) {
                        boolean[] w = new boolean[11];
                        for (int k = 0; k < 11; k++) w[k] = pass == 0 ? m[a][b + k] : m[b + k][a];
                        if (matches(w, true) || matches(w, false)) p += 40;
                    }
                }
            }
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    if (m[y][x]) dark++;
                    if (x + 1 < size && y + 1 < size) {
                        boolean c = m[y][x];
                        if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) p += 3;
                    }
                }
            }
            int total = size * size;
            int k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1;
            p += Math.max(0, k) * 10L;
            return p;
        }

        private static final boolean[] FINDER_LIKE = {true, false, true, true, true, false, true};

        private static boolean matches(boolean[] w, boolean lightAfter) {
            int off = lightAfter ? 0 : 4;
            for (int k = 0; k < 7; k++) if (w[off + k] != FINDER_LIKE[k]) return false;
            int lightStart = lightAfter ? 7 : 0;
            for (int k = 0; k < 4; k++) if (w[lightStart + k]) return false;
            return true;
        }
    }

    static final class BitBuffer {
        private byte[] buf = new byte[64];
        int length;

        void append(int val, int len) {
            for (int i = len - 1; i >= 0; i--) {
                if ((length >>> 3) >= buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
                if (((val >>> i) & 1) != 0) buf[length >>> 3] |= (byte) (0x80 >>> (length & 7));
                length++;
            }
        }

        byte[] toBytes() { return Arrays.copyOf(buf, length / 8); }
    }

    // ------------------------------------------------------------------ PNG: one container writer, two row builders

    static final class Png {
        /** QR row builder: truecolor RGB, one module = scale x scale pixels. */
        static byte[] qr(QrCode qr, int scale, int margin, int fg, int bg) {
            int dim = (qr.size + 2 * margin) * scale;
            boolean[] lookup = new boolean[dim];   // reused per row
            byte[] raw = new byte[(dim * 3 + 1) * dim];
            byte fr = (byte) (fg >> 16), fgG = (byte) (fg >> 8), fb = (byte) fg;
            byte br = (byte) (bg >> 16), bgG = (byte) (bg >> 8), bb = (byte) bg;
            int p = 0;
            for (int py = 0; py < dim; py++) {
                int my = py / scale - margin;
                for (int px = 0; px < dim; px++) {
                    int mx = px / scale - margin;
                    lookup[px] = mx >= 0 && my >= 0 && mx < qr.size && my < qr.size && qr.get(mx, my);
                }
                raw[p++] = 0;   // filter: none
                for (int px = 0; px < dim; px++) {
                    if (lookup[px]) { raw[p++] = fr; raw[p++] = fgG; raw[p++] = fb; }
                    else { raw[p++] = br; raw[p++] = bgG; raw[p++] = bb; }
                }
            }
            return encode(dim, dim, 2, raw);
        }

        /** PNG container: signature, IHDR (8-bit, colorType 0 gray or 2 RGB), one IDAT via Deflater, IEND. */
        static byte[] encode(int width, int height, int colorType, byte[] raw) {
            Deflater deflater = new Deflater(Deflater.BEST_SPEED);
            ByteArrayOutputStream idat = new ByteArrayOutputStream(raw.length / 20 + 64);
            try {
                deflater.setInput(raw);
                deflater.finish();
                byte[] chunk = new byte[16384];
                while (!deflater.finished()) idat.write(chunk, 0, deflater.deflate(chunk));
            } finally {
                deflater.end();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(idat.size() + 64);
            out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
            byte[] ihdr = new byte[13];
            putInt(ihdr, 0, width);
            putInt(ihdr, 4, height);
            ihdr[8] = 8;                    // bit depth
            ihdr[9] = (byte) colorType;     // 0 = grayscale, 2 = truecolor RGB
            writeChunk(out, "IHDR", ihdr);
            writeChunk(out, "IDAT", idat.toByteArray());
            writeChunk(out, "IEND", new byte[0]);
            return out.toByteArray();
        }

        private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) {
            byte[] len = new byte[4];
            putInt(len, 0, data.length);
            out.writeBytes(len);
            byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
            out.writeBytes(typeBytes);
            out.writeBytes(data);
            CRC32 crc = new CRC32();
            crc.update(typeBytes);
            crc.update(data);
            byte[] c = new byte[4];
            putInt(c, 0, (int) crc.getValue());
            out.writeBytes(c);
        }

        private static void putInt(byte[] b, int off, int v) {
            b[off] = (byte) (v >>> 24); b[off + 1] = (byte) (v >>> 16); b[off + 2] = (byte) (v >>> 8); b[off + 3] = (byte) v;
        }
    }

    static final class Svg {
        static String render(QrCode qr, int margin, int fg, int bg) {
            int dim = qr.size + 2 * margin;
            StringBuilder sb = new StringBuilder(qr.size * qr.size * 6 + 256);
            sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
              .append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ").append(dim).append(' ').append(dim)
              .append("\" shape-rendering=\"crispEdges\">")
              .append(String.format("<rect width=\"100%%\" height=\"100%%\" fill=\"#%06x\"/>", bg))
              .append(String.format("<path fill=\"#%06x\" d=\"", fg));
            for (int y = 0; y < qr.size; y++) {
                for (int x = 0; x < qr.size; x++) {
                    if (!qr.get(x, y)) continue;
                    int run = 1;
                    while (x + run < qr.size && qr.get(x + run, y)) run++;
                    sb.append('M').append(x + margin).append(',').append(y + margin).append('h').append(run).append("v1h-").append(run).append('z');
                    x += run - 1;
                }
            }
            return sb.append("\"/></svg>").toString();
        }
    }

    // ------------------------------------------------------------------ Code 128 (BarcodeForge, FNC1/GS1 branches removed)

    static final class Code128 {
        static final int QUIET = 10;   // default quiet zone, in modules
        static final int MAX_LENGTH = 80;

        private static final String[] C128 = {
                "212222", "222122", "222221", "121223", "121322", "131222", "122213", "122312", "132212", "221213",
                "221312", "231212", "112232", "122132", "122231", "113222", "123122", "123221", "223211", "221132",
                "221231", "213212", "223112", "312131", "311222", "321122", "321221", "312212", "322112", "322211",
                "212123", "212321", "232121", "111323", "131123", "131321", "112313", "132113", "132311", "211313",
                "231113", "231311", "112133", "112331", "132131", "113123", "113321", "133121", "313121", "211331",
                "231131", "213113", "213311", "213131", "311123", "311321", "331121", "312113", "312311", "332111",
                "314111", "221411", "431111", "111224", "111422", "121124", "121421", "141122", "141221", "112214",
                "112412", "122114", "122411", "142112", "142211", "241211", "221114", "413111", "241112", "134111",
                "111242", "121142", "121241", "114212", "124112", "124211", "411212", "421112", "421211", "212141",
                "214121", "412121", "111143", "111341", "131141", "114113", "114311", "411113", "411311", "113141",
                "114131", "311141", "411131", "211412", "211214", "211232", "2331112"};
        private static final int SET_A = 101, SET_B = 100, SET_C = 99, START_A = 103, START_B = 104, START_C = 105, STOP = 106;

        /** The symbol's modules (true = bar) for ASCII data of at most 80 characters. */
        static boolean[] encode(String data) {
            List<Integer> vals = values(chars(data));
            StringBuilder widths = new StringBuilder();
            for (int val : vals) widths.append(C128[val]);
            return fromWidths(widths.toString());
        }

        private static int[] chars(String data) {
            if (data.length() > MAX_LENGTH) throw new IllegalArgumentException("Code 128 data is limited to " + MAX_LENGTH + " characters.");
            int[] out = new int[data.length()];
            for (int i = 0; i < data.length(); i++) {
                char ch = data.charAt(i);
                if (ch > 127) throw new IllegalArgumentException("Code 128 supports ASCII only (character " + (i + 1) + " is not ASCII).");
                out[i] = ch;
            }
            return out;
        }

        private static int digitRun(int[] s, int from) {
            int n = 0;
            while (from + n < s.length && s[from + n] >= '0' && s[from + n] <= '9') n++;
            return n;
        }

        /** Greedy A/B/C selection: C for digit runs of 4+ (6+ mid-symbol), A only when control characters force it. */
        static List<Integer> values(int[] s) {
            List<Integer> v = new ArrayList<>();
            int i = 0, set;
            int lead = digitRun(s, 0);
            if (lead >= 4 || (lead == s.length && lead >= 2 && lead % 2 == 0)) { set = SET_C; v.add(START_C); }
            else if (needsA(s, 0)) { set = SET_A; v.add(START_A); }
            else { set = SET_B; v.add(START_B); }
            while (i < s.length) {
                int ch = s[i];
                if (set == SET_C) {
                    int run = digitRun(s, i);
                    if (run >= 2) { v.add((s[i] - '0') * 10 + (s[i + 1] - '0')); i += 2; continue; }
                    set = needsA(s, i) ? SET_A : SET_B;
                    v.add(set);
                    continue;
                }
                int run = digitRun(s, i);
                if (run >= 6 || (run >= 4 && i + run == s.length)) {
                    if (run % 2 == 1) { v.add(valueIn(set, ch)); i++; }
                    set = SET_C;
                    v.add(SET_C);
                    continue;
                }
                if (set == SET_B && ch < 32) { set = SET_A; v.add(SET_A); }
                else if (set == SET_A && ch >= 96) { set = SET_B; v.add(SET_B); }
                v.add(valueIn(set, ch));
                i++;
            }
            int sum = v.get(0);
            for (int k = 1; k < v.size(); k++) sum += k * v.get(k);
            v.add(sum % 103);
            v.add(STOP);
            return v;
        }

        private static boolean needsA(int[] s, int from) {
            for (int k = from; k < s.length; k++) {
                if (s[k] < 32) return true;
                if (s[k] >= 96) return false;
            }
            return false;
        }

        private static int valueIn(int set, int ch) { return set == SET_A ? (ch < 32 ? ch + 64 : ch - 32) : ch - 32; }

        /** Alternating bar/space widths, starting with a bar. */
        static boolean[] fromWidths(String w) {
            int n = 0;
            for (int k = 0; k < w.length(); k++) n += w.charAt(k) - '0';
            boolean[] out = new boolean[n];
            int p = 0;
            for (int k = 0; k < w.length(); k++) {
                int len = w.charAt(k) - '0';
                for (int j = 0; j < len; j++) out[p++] = k % 2 == 0;
            }
            return out;
        }

        static String printable(String s) {
            StringBuilder sb = new StringBuilder();
            for (char ch : s.toCharArray()) sb.append(ch >= 32 && ch < 127 ? ch : ' ');
            return sb.toString();
        }
    }

    // ------------------------------------------------------------------ Linear barcode raster (BarcodeForge Image.linear, no guard or bearer bars)

    static final class Raster {
        final int w, h;
        final byte[] cov;   // 0 = background, 255 = foreground
        final StringBuilder svgBody = new StringBuilder();

        private Raster(int w, int h) { this.w = w; this.h = h; this.cov = new byte[w * h]; }

        /** {width, height} of the unrotated image, computed without allocating it. */
        static int[] dims(int modules, int scale, int barH, int quiet, boolean text, int textSize) {
            int pad = Math.max(2, 2 * scale);
            int width = (modules + 2 * quiet) * scale;
            int textTop = pad + barH + textSize / 4;
            int height = text ? textTop + (int) Math.ceil(Font.FONT_H * textSize / 32.0) + pad : pad + barH + pad;
            return new int[]{width, height};
        }

        static Raster linear(boolean[] bars, String label, int scale, int barH, int quiet, boolean text, int textSize) {
            int n = bars.length;
            int pad = Math.max(2, 2 * scale);
            int[] d = dims(n, scale, barH, quiet, text, textSize);
            int textTop = pad + barH + textSize / 4;
            Raster img = new Raster(d[0], d[1]);
            int x0 = quiet * scale, y0 = pad;
            StringBuilder path = new StringBuilder();
            for (int k = 0; k < n; k++) {
                if (!bars[k]) continue;
                int run = 1;
                while (k + run < n && bars[k + run]) run++;
                img.rect(x0 + k * scale, y0, run * scale, barH);
                path.append('M').append(x0 + k * scale).append(',').append(y0).append('h').append(run * scale).append('v').append(barH).append('h').append(-run * scale).append('z');
                k += run - 1;
            }
            img.svgBody.append("<path fill=\"FG\" d=\"").append(path).append("\"/>");
            if (text && !label.isBlank()) {
                double cx = x0 + n / 2.0 * scale;
                Font.draw(img, label, cx, textTop, textSize);
                img.svgBody.append("<text x=\"").append(fmt(cx)).append("\" y=\"").append(textTop + textSize * 0.8)
                        .append("\" font-family=\"DejaVu Sans Mono,Consolas,monospace\" font-size=\"").append(textSize)
                        .append("\" text-anchor=\"middle\" fill=\"FG\">").append(xml(label)).append("</text>");
            }
            return img;
        }

        void rect(int x, int y, int rw, int rh) {
            for (int yy = Math.max(0, y); yy < Math.min(h, y + rh); yy++) {
                for (int xx = Math.max(0, x); xx < Math.min(w, x + rw); xx++) cov[yy * w + xx] = (byte) 255;
            }
        }

        String svg(int fg, int bg, int rotate) {
            String fgs = String.format("#%06x", fg);
            int vw = rotate % 180 == 0 ? w : h, vh = rotate % 180 == 0 ? h : w;
            String transform = switch (rotate) {
                case 90 -> "translate(" + h + ",0) rotate(90)";
                case 180 -> "translate(" + w + "," + h + ") rotate(180)";
                case 270 -> "translate(0," + w + ") rotate(270)";
                default -> null;
            };
            StringBuilder sb = new StringBuilder(svgBody.length() + 300);
            sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(vw)
              .append("\" height=\"").append(vh).append("\" viewBox=\"0 0 ").append(vw).append(' ').append(vh).append("\">")
              .append(String.format("<rect width=\"100%%\" height=\"100%%\" fill=\"#%06x\"/>", bg));
            if (transform != null) sb.append("<g transform=\"").append(transform).append("\">");
            sb.append(svgBody.toString().replace("\"FG\"", "\"" + fgs + "\""));
            if (transform != null) sb.append("</g>");
            return sb.append("</svg>").toString();
        }

        byte[] png(int fg, int bg, int rotate) {
            int ow = rotate % 180 == 0 ? w : h, oh = rotate % 180 == 0 ? h : w;
            boolean gray = (fg == 0 && bg == 0xFFFFFF);
            int bpp = gray ? 1 : 3;
            byte[] raw = new byte[(ow * bpp + 1) * oh];
            int p = 0;
            int fr = fg >> 16 & 255, fgG = fg >> 8 & 255, fb = fg & 255, br = bg >> 16 & 255, bgG = bg >> 8 & 255, bb = bg & 255;
            for (int oy = 0; oy < oh; oy++) {
                raw[p++] = 0;
                for (int ox = 0; ox < ow; ox++) {
                    int sx, sy;
                    switch (rotate) {
                        case 90 -> { sx = oy; sy = h - 1 - ox; }
                        case 180 -> { sx = w - 1 - ox; sy = h - 1 - oy; }
                        case 270 -> { sx = w - 1 - oy; sy = ox; }
                        default -> { sx = ox; sy = oy; }
                    }
                    int a = cov[sy * w + sx] & 255;
                    if (gray) raw[p++] = (byte) (255 - a);
                    else {
                        raw[p++] = (byte) (br + (fr - br) * a / 255);
                        raw[p++] = (byte) (bgG + (fgG - bgG) * a / 255);
                        raw[p++] = (byte) (bb + (fb - bb) * a / 255);
                    }
                }
            }
            return Png.encode(ow, oh, gray ? 0 : 2, raw);
        }

        private static String fmt(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.format(Locale.ROOT, "%.2f", d); }

        private static String xml(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }
    }

    // ------------------------------------------------------------------ Embedded font (DejaVu Sans Mono 32 px, 4-bit coverage, ASCII 32-126)

    static final class Font {
        private static byte[] glyphs;   // FONT_W*FONT_H coverage per glyph, 0..15

        static void init() {
            try {
                byte[] packed = Base64.getDecoder().decode(FONT_DATA);
                Inflater inf = new Inflater();
                inf.setInput(packed);
                byte[] buf = new byte[(95 * FONT_W * FONT_H + 1) / 2];
                int n = 0;
                while (n < buf.length && !inf.finished()) n += inf.inflate(buf, n, buf.length - n);
                inf.end();
                glyphs = new byte[95 * FONT_W * FONT_H];
                for (int i = 0; i < glyphs.length; i++) glyphs[i] = (byte) ((i % 2 == 0 ? buf[i / 2] >> 4 : buf[i / 2]) & 15);
            } catch (Exception e) {
                throw new IllegalStateException("Embedded font is corrupt", e);
            }
        }

        private static double cov(int glyph, double gx, double gy) {
            int x0 = (int) Math.floor(gx), y0 = (int) Math.floor(gy);
            double fx = gx - x0, fy = gy - y0;
            return lerp(lerp(at(glyph, x0, y0), at(glyph, x0 + 1, y0), fx), lerp(at(glyph, x0, y0 + 1), at(glyph, x0 + 1, y0 + 1), fx), fy);
        }

        private static double at(int g, int x, int y) {
            if (x < 0 || y < 0 || x >= FONT_W || y >= FONT_H) return 0;
            return glyphs[g * FONT_W * FONT_H + y * FONT_W + x] / 15.0;
        }

        private static double lerp(double a, double b, double t) { return a + (b - a) * t; }

        /** Draw text horizontally centred on cx, top at y; size = em size in px. */
        static void draw(Raster img, String s, double cx, int top, int size) {
            double k = size / 32.0;                        // generated at 32 px
            double adv = FONT_W * k;
            double left = cx - adv * s.length() / 2.0;
            int ph = (int) Math.ceil(FONT_H * k);
            for (int ci = 0; ci < s.length(); ci++) {
                int ch = s.charAt(ci);
                if (ch < 32 || ch > 126 || ch == 32) continue;
                int g = ch - 32;
                double gx0 = left + ci * adv;
                int px0 = (int) Math.floor(gx0), px1 = (int) Math.ceil(gx0 + adv);
                for (int py = 0; py < ph; py++) {
                    int iy = top + py;
                    if (iy < 0 || iy >= img.h) continue;
                    for (int px = px0; px <= px1; px++) {
                        if (px < 0 || px >= img.w) continue;
                        double c = k >= 1 ? cov(g, (px + 0.5 - gx0) / k - 0.5, (py + 0.5) / k - 0.5) : boxCov(g, (px - gx0) / k, py / k, 1 / k);
                        if (c <= 0) continue;
                        int idx = iy * img.w + px;
                        int v = Math.max(img.cov[idx] & 255, (int) Math.round(Math.min(1, c) * 255));
                        img.cov[idx] = (byte) v;
                    }
                }
            }
        }

        /** Area-average when shrinking, so small text stays legible. */
        private static double boxCov(int g, double gx, double gy, double span) {
            double sum = 0;
            int n = 0;
            for (double y = gy; y < gy + span; y += 0.5) for (double x = gx; x < gx + span; x += 0.5) { sum += cov(g, x, y); n++; }
            return n == 0 ? 0 : sum / n;
        }

    static final int FONT_W = 19, FONT_H = 38, FONT_ASCENT = 30;
    private static final String FONT_DATA =
        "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" +
        "lw==";
    }
}
