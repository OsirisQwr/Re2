package ch.plum.re2recomp;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Entry table of an RE Engine PAK ("KPKA"), as far as Fluffy-style invalidation needs it. Android-free.
 *
 * Header (16 bytes): magic, u8 major, u8 minor, u16 flags, u32 entry count, u32 fingerprint.
 * Entry: v4 = 48 bytes, path hashes at +0/+4; v2 = 24 bytes, path hashes at +16/+20.
 * An entry is "invalidated" by zeroing its two path hashes: the engine no longer finds it in the PAK and
 * reads the loose file under natives/ instead. Writing the original bytes back undoes it.
 */
final class PakFile {
    private static final int MAGIC = 0x414B504B;

    final File file;
    final int major, flags, entrySize, hashAt;
    /** path hash -> file positions of the entries that carry it. */
    final Map<Long, List<Long>> entries = new HashMap<>();

    private PakFile(File file, int major, int flags) {
        this.file = file;
        this.major = major;
        this.flags = flags;
        this.entrySize = major == 2 ? 24 : 48;
        this.hashAt = major == 2 ? 16 : 0;
    }

    static boolean isPak(File f) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            return r.length() >= 16 && Integer.reverseBytes(r.readInt()) == MAGIC;
        } catch (IOException e) {
            return false;
        }
    }

    /** Writes loose files as an uncompressed, unencrypted patch PAK. names[i] is the in-game path of files[i]. */
    static void write(File out, int major, List<String> names, List<File> files) throws IOException {
        int size = major == 2 ? 24 : 48, n = names.size();
        ByteBuffer t = ByteBuffer.allocate(16 + n * size).order(ByteOrder.LITTLE_ENDIAN);
        t.putInt(MAGIC).put((byte) major).put((byte) 0).putShort((short) 0).putInt(n).putInt(0);
        long offset = t.capacity();
        for (int i = 0; i < n; i++) {
            long len = files.get(i).length(), hash = pathHash(names.get(i));
            if (major == 2) t.putLong(offset).putLong(len).putLong(hash);
            else t.putLong(hash).putLong(offset).putLong(len).putLong(len).putLong(0).putLong(0);
            offset += len;
        }
        try (java.io.OutputStream o = new java.io.FileOutputStream(out)) {
            o.write(t.array());
            byte[] buf = new byte[1 << 16];
            for (File f : files) {
                try (java.io.InputStream in = new java.io.FileInputStream(f)) {
                    for (int r; (r = in.read(buf)) > 0; ) o.write(buf, 0, r);
                }
            }
        }
    }

    /** True when the entry table can be read and edited as it lies on disk (not encrypted). */
    boolean editable() { return flags == 0; }

    static int majorOf(File f) throws IOException {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            r.seek(4);
            return r.read() == 2 ? 2 : 4;
        }
    }

    static PakFile open(File f) throws IOException {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            byte[] h = new byte[16];
            r.readFully(h);
            ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
            if (b.getInt(0) != MAGIC) throw new IOException("not a PAK: " + f.getName());
            int major = h[4];
            if (major != 2 && major != 4) throw new IOException("unsupported PAK version " + major + ": " + f.getName());
            PakFile p = new PakFile(f, major, b.getShort(6) & 0xFFFF);
            long count = b.getInt(8) & 0xFFFFFFFFL;
            if (count * p.entrySize > r.length() - 16 || count > 4_000_000) throw new IOException("damaged PAK: " + f.getName());
            if (!p.editable()) return p;
            byte[] table = new byte[(int) count * p.entrySize];
            r.readFully(table);
            ByteBuffer t = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) {
                int at = i * p.entrySize + p.hashAt;
                long key = key(t.getInt(at), t.getInt(at + 4));
                if (key != 0) p.entries.computeIfAbsent(key, k -> new ArrayList<>(1)).add(16L + (long) i * p.entrySize);
            }
            return p;
        }
    }

    private static long key(int lower, int upper) { return ((long) upper << 32) | (lower & 0xFFFFFFFFL); }

    /** The engine's key for a path: MurmurHash3 of the lower-case and the upper-case UTF-16LE spelling. */
    static long pathHash(String path) {
        return key(murmur3(path.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_16LE)),
                murmur3(path.toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_16LE)));
    }

    static int murmur3(byte[] d) {
        int h = 0xFFFFFFFF, i = 0;
        for (; i + 4 <= d.length; i += 4) {
            int k = (d[i] & 0xFF) | (d[i + 1] & 0xFF) << 8 | (d[i + 2] & 0xFF) << 16 | (d[i + 3] & 0xFF) << 24;
            h ^= Integer.rotateLeft(k * 0xcc9e2d51, 15) * 0x1b873593;
            h = Integer.rotateLeft(h, 13) * 5 + 0xe6546b64;
        }
        int k = 0;
        for (int j = d.length - 1; j >= i; j--) k = (k << 8) | (d[j] & 0xFF);
        h ^= Integer.rotateLeft(k * 0xcc9e2d51, 15) * 0x1b873593;
        h ^= d.length;
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        return h ^ (h >>> 16);
    }

    byte[] readEntry(RandomAccessFile r, long pos) throws IOException {
        byte[] e = new byte[entrySize];
        r.seek(pos);
        r.readFully(e);
        return e;
    }

    /**
     * Puts an invalidated entry back. Only writes when the bytes on disk are exactly {@code original} with the
     * hashes zeroed, so a PAK that was replaced since (game update, re-import) is never touched.
     */
    static boolean restore(File f, long pos, byte[] original) throws IOException {
        if (!f.isFile() || f.length() < pos + original.length) return false;
        int hashAt = original.length == 24 ? 16 : 0;
        byte[] zeroed = original.clone();
        for (int i = 0; i < 8; i++) zeroed[hashAt + i] = 0;
        try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
            byte[] now = new byte[original.length];
            r.seek(pos);
            r.readFully(now);
            if (!java.util.Arrays.equals(now, zeroed)) return false;
            r.seek(pos + hashAt);
            r.write(original, hashAt, 8);
            return true;
        }
    }
}
