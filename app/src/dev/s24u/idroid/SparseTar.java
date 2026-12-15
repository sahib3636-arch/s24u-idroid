package dev.s24u.idroid;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Streaming tar extractor with real sparse-file support (pure JVM, no Android types).
 *
 * Why not commons-compress: Inferno disk sets are made with GNU `tar --sparse` and hold a
 * 32 GiB (apparent) root disk. GNU tar stores sizes above 8 GiB in base-256 binary, and
 * commons-compress 1.26–1.28 parses the old-GNU sparse "real size" field as octal only →
 * "Corrupted TAR archive" (reproduced: ivm/android/proof/commons-compress-sparse-repro.txt).
 *
 * Supported: ustar/GNU headers, base-256 numbers, GNU long names ('L'/'K'), PAX ('x'/'g':
 * path, size, GNU.sparse 0.0 / 0.1 / 1.0), old-GNU sparse ('S' + extension blocks).
 * Sparse members are written segment-by-segment at their offsets and then extended to the
 * real size, so holes stay holes and nothing reads through gigabytes of zeros.
 * Regular members also skip all-zero 256 KiB chunks (holes for plain tars too).
 */
public final class SparseTar {
    public interface Listener {
        /** A member is about to be written. */
        void member(String name, long realSize);
        /** Called every few MB with the running count of member bytes written or skipped. */
        void progress(long bytes);
    }

    public static final class Result {
        public int files;
        public long bytes;          // logical bytes (holes included)
        public long stored;         // bytes that were actually in the archive
        public final List<String> names = new ArrayList<>();
    }

    private static final int BLOCK = 512;
    private final InputStream in;
    private final byte[] hdr = new byte[BLOCK];
    private final byte[] buf = new byte[1 << 18];

    private SparseTar(InputStream in) { this.in = in; }

    /** Extract every regular file/dir under {@code dest}; paths escaping dest are refused. */
    public static Result extract(InputStream decoded, File dest, Listener l) throws IOException {
        return new SparseTar(decoded).run(dest, l);
    }

    /** Name of the first member (to classify an archive without extracting it). */
    public static String firstName(InputStream decoded) throws IOException {
        SparseTar t = new SparseTar(decoded);
        if (!t.readBlock(t.hdr)) return null;
        return cstr(t.hdr, 0, 100);
    }

    // ------------------------------------------------------------------------------------

    private Result run(File dest, Listener l) throws IOException {
        Result r = new Result();
        String destPath = dest.getCanonicalPath() + File.separator;
        String longName = null;
        Map<String, String> pax = new HashMap<>(), gpax = new HashMap<>();
        int zeros = 0;
        while (true) {
            if (!readBlock(hdr)) break;                        // EOF without the end blocks: tolerated
            if (allZero(hdr, BLOCK)) { if (++zeros == 2) break; else continue; }
            zeros = 0;
            verifyChecksum(hdr);
            char type = (char) hdr[156];
            long size = num(hdr, 124, 12);
            String name = cstr(hdr, 0, 100);
            boolean ustar = cstr(hdr, 257, 6).startsWith("ustar");
            boolean gnu = ustar && hdr[262] == ' ';            // "ustar  \0" = GNU layout
            if (ustar && !gnu) {                               // POSIX prefix field
                String prefix = cstr(hdr, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
            }
            switch (type) {
                case 'L': longName = trimNul(new String(readData(size), StandardCharsets.UTF_8)); continue;
                case 'K': skip(size); continue;
                case 'x': pax = parsePax(readData(size)); continue;
                case 'g': gpax.putAll(parsePax(readData(size))); continue;
                default: break;
            }
            Map<String, String> p = new HashMap<>(gpax); p.putAll(pax); pax = new HashMap<>();
            if (longName != null) { name = longName; longName = null; }
            if (p.containsKey("path")) name = p.get("path");
            if (p.containsKey("GNU.sparse.name")) name = p.get("GNU.sparse.name");
            if (p.containsKey("size")) size = Long.parseLong(p.get("size"));

            File out = new File(dest, name);
            String op = out.getCanonicalPath();
            if (!(op + File.separator).startsWith(destPath) && !op.equals(dest.getCanonicalPath()))
                throw new IOException("unsafe path in archive: " + name);

            if (type == '5') { out.mkdirs(); skip(size); continue; }
            if (type != '0' && type != '\0' && type != '7' && type != 'S') { skip(size); continue; }  // links/devices: not in disk sets

            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            List<long[]> map = null; long real = size; long dataLeft = size;
            if (type == 'S') {                                  // old GNU sparse
                map = new ArrayList<>();
                addGnuSparse(map, hdr, 386, 4);
                real = num(hdr, 483, 12);
                boolean ext = hdr[482] != 0;
                byte[] eb = new byte[BLOCK];
                while (ext) {
                    readFully(eb, BLOCK);
                    addGnuSparse(map, eb, 0, 21);
                    ext = eb[504] != 0;
                }
            } else if (p.containsKey("GNU.sparse.major") && "1".equals(p.get("GNU.sparse.major"))) {
                real = Long.parseLong(p.get("GNU.sparse.realsize"));          // PAX 1.0: map at data start
                long[] consumed = new long[1];
                map = readPax10Map(consumed);
                dataLeft = size - consumed[0];
            } else if (p.containsKey("GNU.sparse.map")) {                     // PAX 0.1
                map = new ArrayList<>();
                String[] v = p.get("GNU.sparse.map").split(",");
                for (int i = 0; i + 1 < v.length; i += 2) map.add(new long[]{Long.parseLong(v[i]), Long.parseLong(v[i + 1])});
                real = Long.parseLong(p.getOrDefault("GNU.sparse.size", p.getOrDefault("GNU.sparse.realsize", String.valueOf(size))));
            } else if (p.containsKey("GNU.sparse.realsize") || p.containsKey("GNU.sparse.size")) {
                throw new IOException("unsupported GNU sparse 0.0 member: " + name);
            }

            if (l != null) l.member(name, real);
            try (RandomAccessFile f = new RandomAccessFile(out, "rw")) {
                f.setLength(0);
                if (map == null) {
                    writeRun(f, 0, size, r, l);
                } else {
                    long sum = 0;
                    for (long[] s : map) {
                        if (s[1] == 0) continue;
                        writeRun(f, s[0], s[1], r, l);
                        sum += s[1];
                    }
                    if (sum > dataLeft) throw new IOException("sparse map larger than stored data: " + name);
                    skipRaw(dataLeft - sum);
                    r.bytes += real - sum;                         // holes count as done
                    if (l != null) l.progress(r.bytes);
                }
                f.setLength(real);
            }
            skipRaw(pad(size));
            r.files++; r.names.add(name);
        }
        return r;
    }

    private void writeRun(RandomAccessFile f, long off, long len, Result r, Listener l) throws IOException {
        long pos = 0, lastNote = r.bytes;
        while (pos < len) {
            int n = (int) Math.min(buf.length, len - pos);
            readFully(buf, n);
            if (!allZero(buf, n)) { f.seek(off + pos); f.write(buf, 0, n); }
            pos += n; r.bytes += n; r.stored += n;
            if (l != null && r.bytes - lastNote >= (8L << 20)) { lastNote = r.bytes; l.progress(r.bytes); }
        }
    }

    private List<long[]> readPax10Map(long[] consumed) throws IOException {
        // Decimal numbers, one per line: count, then offset/size pairs; padded to a block.
        byte[] b = new byte[BLOCK]; int bp = BLOCK; long used = 0;
        List<Long> nums = new ArrayList<>(); long want = -1; StringBuilder cur = new StringBuilder();
        while (want < 0 || nums.size() < 1 + 2 * want) {
            if (bp == BLOCK) { readFully(b, BLOCK); used += BLOCK; bp = 0; }
            char c = (char) b[bp++];
            if (c == '\n') { nums.add(Long.parseLong(cur.toString())); cur.setLength(0); if (nums.size() == 1) want = nums.get(0); }
            else cur.append(c);
        }
        consumed[0] = used;
        List<long[]> m = new ArrayList<>();
        for (int i = 1; i + 1 < nums.size(); i += 2) m.add(new long[]{nums.get(i), nums.get(i + 1)});
        return m;
    }

    private static void addGnuSparse(List<long[]> map, byte[] b, int at, int count) {
        for (int i = 0; i < count; i++) {
            int o = at + i * 24;
            if (b[o] == 0) break;
            map.add(new long[]{num(b, o, 12), num(b, o + 12, 12)});
        }
    }

    private static Map<String, String> parsePax(byte[] d) throws IOException {
        Map<String, String> m = new HashMap<>();
        int i = 0;
        while (i < d.length) {
            int sp = i; while (sp < d.length && d[sp] != ' ') sp++;
            if (sp >= d.length) break;
            int len = Integer.parseInt(new String(d, i, sp - i, StandardCharsets.US_ASCII).trim());
            if (len <= 0 || i + len > d.length) throw new IOException("bad PAX record");
            String rec = new String(d, sp + 1, i + len - sp - 2, StandardCharsets.UTF_8);
            int eq = rec.indexOf('=');
            if (eq > 0) m.put(rec.substring(0, eq), rec.substring(eq + 1));
            i += len;
        }
        return m;
    }

    // ---- low-level I/O -------------------------------------------------------------------

    private boolean readBlock(byte[] b) throws IOException {
        int got = 0;
        while (got < BLOCK) {
            int n = in.read(b, got, BLOCK - got);
            if (n < 0) { if (got == 0) return false; throw new EOFException("archive ended inside a header — the download is incomplete"); }
            got += n;
        }
        return true;
    }

    private void readFully(byte[] b, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(b, got, len - got);
            if (n < 0) throw new EOFException("archive ended early — the download is incomplete (re-download and compare the size)");
            got += n;
        }
    }

    private byte[] readData(long size) throws IOException {
        if (size > (16 << 20)) throw new IOException("oversized tar metadata block");
        byte[] d = new byte[(int) size];
        readFully(d, d.length);
        skipRaw(pad(size));
        return d;
    }

    private void skip(long size) throws IOException { skipRaw(size + pad(size)); }

    private void skipRaw(long n) throws IOException {
        while (n > 0) { int k = (int) Math.min(buf.length, n); readFully(buf, k); n -= k; }
    }

    private static long pad(long size) { long m = size % BLOCK; return m == 0 ? 0 : BLOCK - m; }

    /** Octal (space/NUL terminated) or GNU base-256 (high bit set; two's complement). */
    static long num(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) {
            long v = b[off] & 0x3f;                                   // drop the marker bit
            if ((b[off] & 0x40) != 0) v |= ~0x3fL;                     // negative (never valid for sizes)
            for (int i = 1; i < len; i++) v = (v << 8) | (b[off + i] & 0xff);
            return v;
        }
        long v = 0; int i = off, end = off + len;
        while (i < end && (b[i] == ' ' || b[i] == 0)) i++;
        for (; i < end; i++) {
            byte c = b[i];
            if (c == ' ' || c == 0) break;
            if (c < '0' || c > '7') throw new IllegalArgumentException("bad octal field");
            v = (v << 3) + (c - '0');
        }
        return v;
    }

    private static void verifyChecksum(byte[] h) throws IOException {
        long want = num(h, 148, 8);
        long s = 0;
        for (int i = 0; i < BLOCK; i++) s += (i >= 148 && i < 156) ? ' ' : (h[i] & 0xff);
        if (s != want) {
            long ss = 0;                                              // some writers use signed bytes
            for (int i = 0; i < BLOCK; i++) ss += (i >= 148 && i < 156) ? ' ' : h[i];
            if (ss != want) throw new IOException("not a tar archive, or it is damaged (header checksum mismatch)");
        }
    }

    private static String cstr(byte[] b, int off, int len) {
        int e = off; while (e < off + len && b[e] != 0) e++;
        return new String(b, off, e - off, StandardCharsets.UTF_8);
    }

    private static String trimNul(String s) { int z = s.indexOf('\0'); return z >= 0 ? s.substring(0, z) : s; }

    private static boolean allZero(byte[] b, int n) {
        for (int i = 0; i < n; i++) if (b[i] != 0) return false;
        return true;
    }
}
