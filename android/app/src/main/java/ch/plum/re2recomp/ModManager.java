package ch.plum.re2recomp;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import net.sf.sevenzipjbinding.ExtractAskMode;
import net.sf.sevenzipjbinding.ExtractOperationResult;
import net.sf.sevenzipjbinding.IArchiveExtractCallback;
import net.sf.sevenzipjbinding.IInArchive;
import net.sf.sevenzipjbinding.IInStream;
import net.sf.sevenzipjbinding.ISequentialOutStream;
import net.sf.sevenzipjbinding.PropID;
import net.sf.sevenzipjbinding.SevenZip;
import net.sf.sevenzipjbinding.SevenZipException;

/**
 * Mod manager that installs the way Fluffy Mod Manager does. Mods live in {@code <user>/mods/<id>/files/}.
 *
 * Loose {@code natives/x64/...} (RE3: {@code natives/stm/...}) files go into {@code <user>/game_overlay/}, and the matching entries of the game's
 * PAKs are invalidated (see {@link PakFile}) so the engine reads the loose file. PAK mods are copied into the game
 * folder as the next free {@code re_chunk_000.pak.patch_NNN.pak}. Both are journaled and undone before every apply,
 * so disabling or deleting all mods gives back the imported files byte for byte.
 * DLL / REFramework / Lua plug-ins are reported and skipped.
 */
final class ModManager {
    static final class Mod {
        String id, name = "", version = "", author = "", description = "", category = "";
        boolean enabled;
        int files, unsupported;
        long bytes;
    }

    static final class ApplyReport {
        int active, skippedForeign, overridden;
        /** PAK entries switched off for loose files, PAK mods installed as patches. */
        int invalidated, paks;
        /** Per enabled mod: how many of its files the game knows. */
        String detail = "";
        /** Game PAKs whose entry table cannot be edited. */
        int lockedPaks;
        /** Enabled mods of which not one file exists in the game: likely made for another game or version. */
        final List<String> noMatch = new ArrayList<>();
    }

    /** Two mods that ship the same file(s). The mod that is later in the load order wins. */
    static final class Conflict {
        String loserId, loserName, winnerId, winnerName;
        int count;
        List<String> files = new ArrayList<>();
        /** true when both mods are enabled, i.e. the loser is actually being overridden right now. */
        boolean active;
    }

    static final class ImportResult {
        final List<Mod> mods = new ArrayList<>();
    }

    /** An error with a localised message (string resource + args) that the UI can show directly. */
    static final class ModError extends IOException {
        final int res;
        final Object[] args;
        ModError(int res, Object... args) { super("mod error " + res); this.res = res; this.args = args; }
    }

    private static final Object LOCK = new Object();
    private static final int MAX_INFO = 64 * 1024;

    private final File root, overlay, gameDir, indexFile, installedFile, journalFile;

    ModManager(File userDir, File gameDir) {
        this.gameDir = gameDir;
        root = new File(userDir, "mods");
        overlay = new File(userDir, "game_overlay");
        indexFile = new File(root, "index.json");
        installedFile = new File(root, "installed.json");
        journalFile = new File(root, "invalidated.json");
    }

    /** Changes whenever the set of active mod files changes: a running game must then be restarted to see it. */
    static String stamp(File userDir) {
        File f = new File(userDir, "mods/installed.json");
        return f.lastModified() + ":" + f.length();
    }

    // ------------------------------------------------------------------ index

    List<Mod> list() {
        synchronized (LOCK) { return readIndex(); }
    }

    private List<Mod> readIndex() {
        List<Mod> out = new ArrayList<>();
        try {
            if (!indexFile.isFile()) return out;
            JSONArray a = new JSONArray(new String(readAll(indexFile), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Mod m = new Mod();
                m.id = o.getString("id");
                m.name = o.optString("name");
                m.version = o.optString("version");
                m.author = o.optString("author");
                m.description = o.optString("description");
                m.category = o.optString("category");
                m.enabled = o.optBoolean("enabled", false);
                m.files = o.optInt("files");
                m.bytes = o.optLong("bytes");
                m.unsupported = o.optInt("unsupported");
                if (new File(root, m.id).isDirectory()) out.add(m);
            }
        } catch (IOException | JSONException e) {
            // unreadable index: start empty; mod folders stay on disk
        }
        return out;
    }

    private void writeIndex(List<Mod> mods) throws IOException {
        try {
            JSONArray a = new JSONArray();
            for (Mod m : mods) {
                JSONObject o = new JSONObject();
                o.put("id", m.id).put("name", m.name).put("version", m.version).put("author", m.author)
                        .put("description", m.description).put("enabled", m.enabled).put("files", m.files)
                        .put("bytes", m.bytes).put("category", m.category).put("unsupported", m.unsupported);
                a.put(o);
            }
            writeAtomic(indexFile, a.toString());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private Map<String, String> readInstalled() {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            if (!installedFile.isFile()) return out;
            JSONObject o = new JSONObject(new String(readAll(installedFile), StandardCharsets.UTF_8));
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) { String k = it.next(); out.put(k, o.optString(k)); }
        } catch (IOException | JSONException e) {
            // treat as nothing installed
        }
        return out;
    }

    private void writeInstalled(Map<String, String> m) throws IOException {
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : m.entrySet()) o.put(e.getKey(), e.getValue());
            writeAtomic(installedFile, o.toString());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    // ------------------------------------------------------------------ import

    /** Imports a mod archive (ZIP, RAR or 7z). Every variant in it becomes a mod of its own, added disabled. */
    ImportResult importArchive(ContentResolver cr, Uri uri, String displayName) throws IOException {
        try {
            return importZip(cr, uri, displayName);
        } catch (ModError e) {
            if (e.res != R.string.mods_err_not_zip) throw e;       // a readable ZIP with a real problem
        } catch (java.util.zip.ZipException | IllegalArgumentException e) {
            // Deflate64 / LZMA entries or names that are not UTF-8
        }
        return import7z(cr, uri, displayName);
    }

    private ImportResult import7z(ContentResolver cr, Uri uri, String displayName) throws IOException {
        synchronized (LOCK) {
            GameLibrary.Archive.load();
            File temp = new File(root, ".unpack");
            deleteRecursive(temp);
            if (!temp.mkdirs()) throw new IOException("cannot create " + temp);
            Staging st = null;
            try (android.os.ParcelFileDescriptor fd = cr.openFileDescriptor(uri, "r")) {
                if (fd == null) throw new ModError(R.string.mods_err_unreadable);
                try (java.io.FileInputStream file = new java.io.FileInputStream(fd.getFileDescriptor())) {
                    IInArchive in = SevenZip.openInArchive(null, seekable(file.getChannel()));
                    try {
                        Map<Integer, String> entries = new LinkedHashMap<>();
                        for (int i = 0, n = in.getNumberOfItems(); i < n; i++) {
                            if (Boolean.TRUE.equals(in.getProperty(i, PropID.IS_FOLDER))) continue;
                            String c = ModCore.cleanRel((String) in.getProperty(i, PropID.PATH));
                            if (c != null) entries.put(i, c);
                        }
                        if (entries.isEmpty()) throw new ModError(R.string.mods_err_not_zip);
                        st = new Staging(new ArrayList<>(entries.values()));
                        List<Integer> wanted = new ArrayList<>();
                        for (Map.Entry<Integer, String> e : entries.entrySet()) if (st.wants(e.getValue())) wanted.add(e.getKey());
                        int[] indices = new int[wanted.size()];
                        for (int i = 0; i < indices.length; i++) indices[i] = wanted.get(i);
                        Extract out = new Extract(temp);
                        try {
                            in.extract(indices, false, out);
                        } finally {
                            out.close();
                        }
                        if (out.failed != null) throw new IOException(out.failed);
                        for (int i : indices) {
                            File part = new File(temp, Integer.toString(i));
                            try (InputStream body = new java.io.FileInputStream(part)) {
                                st.take(entries.get(i), body);
                            }
                            part.delete();
                        }
                    } finally {
                        in.close();
                    }
                }
                return st.register(displayName);
            } catch (net.sf.sevenzipjbinding.SevenZipException e) {
                if (st != null) st.discard();
                throw new ModError(R.string.mods_err_not_zip);
            } catch (IOException | RuntimeException e) {
                if (st != null) st.discard();
                throw e;
            } finally {
                deleteRecursive(temp);
            }
        }
    }

    private static IInStream seekable(java.nio.channels.FileChannel ch) {
        return new IInStream() {
            @Override public long seek(long off, int origin) throws SevenZipException {
                try {
                    long from = origin == SEEK_SET ? 0 : origin == SEEK_CUR ? ch.position() : ch.size();
                    ch.position(from + off);
                    return ch.position();
                } catch (IOException e) { throw new SevenZipException(e); }
            }
            @Override public int read(byte[] data) throws SevenZipException {
                try { return Math.max(0, ch.read(java.nio.ByteBuffer.wrap(data))); }
                catch (IOException e) { throw new SevenZipException(e); }
            }
            @Override public void close() throws IOException { ch.close(); }
        };
    }

    /** Writes each wanted entry to a file named after its index, so archive names never become paths. */
    private static final class Extract implements IArchiveExtractCallback {
        private final File dir;
        private OutputStream out;
        String failed;
        Extract(File dir) { this.dir = dir; }

        @Override public ISequentialOutStream getStream(int index, ExtractAskMode mode) throws SevenZipException {
            if (mode != ExtractAskMode.EXTRACT) return null;
            close();
            try { out = new FileOutputStream(new File(dir, Integer.toString(index))); }
            catch (IOException e) { throw new SevenZipException(e); }
            return data -> {
                try { out.write(data); }
                catch (IOException e) { throw new SevenZipException(e); }
                return data.length;
            };
        }
        @Override public void setOperationResult(ExtractOperationResult r) {
            close();
            if (r != ExtractOperationResult.OK) failed = "archive is damaged or password protected (" + r + ")";
        }
        void close() {
            if (out == null) return;
            try { out.close(); } catch (IOException e) { failed = String.valueOf(e.getMessage()); }
            out = null;
        }
        @Override public void prepareOperation(ExtractAskMode mode) { }
        @Override public void setTotal(long total) { }
        @Override public void setCompleted(long done) { }
    }

    /** Imports a mod archive (ZIP). */
    ImportResult importZip(ContentResolver cr, Uri uri, String displayName) throws IOException {
        synchronized (LOCK) {
            List<String> names = new ArrayList<>();
            try (InputStream in = cr.openInputStream(uri)) {
                if (in == null) throw new ModError(R.string.mods_err_unreadable);
                try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(in, 1 << 16))) {
                    ZipEntry e;
                    while ((e = z.getNextEntry()) != null) {
                        if (e.isDirectory()) continue;
                        String c = ModCore.cleanRel(e.getName());
                        if (c != null) names.add(c);
                    }
                }
            }
            if (names.isEmpty()) throw new ModError(R.string.mods_err_not_zip);
            Staging st = new Staging(names);
            try {
                try (InputStream in = cr.openInputStream(uri)) {
                    if (in == null) throw new ModError(R.string.mods_err_unreadable);
                    try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(in, 1 << 16))) {
                        ZipEntry e;
                        while ((e = z.getNextEntry()) != null) {
                            if (e.isDirectory()) continue;
                            String c = ModCore.cleanRel(e.getName());
                            if (c != null) st.take(c, z);
                        }
                    }
                }
                return st.register(displayName);
            } catch (IOException | RuntimeException e) {
                st.discard();
                throw e;
            }
        }
    }

    /** Imports an already extracted mod folder chosen through the Storage Access Framework. */
    ImportResult importTree(ContentResolver cr, Uri tree, String displayName) throws IOException {
        synchronized (LOCK) {
            List<String[]> docs = new ArrayList<>();   // {docId, cleaned rel}
            // the player may pick the "natives" folder itself, or the x64 / stm folder inside it
            String picked = displayName == null ? "" : displayName.toLowerCase(Locale.ROOT);
            String prefix = picked.equals("natives") ? "natives/"
                    : picked.equals("x64") || picked.equals("stm") ? "natives/" + picked + "/" : "";
            listTree(cr, tree, DocumentsContract.getTreeDocumentId(tree), prefix, docs, 0);
            List<String> names = new ArrayList<>();
            for (String[] d : docs) names.add(d[1]);
            Staging st = new Staging(names);
            try {
                for (String[] d : docs) {
                    if (!st.wants(d[1])) continue;
                    try (InputStream in = cr.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, d[0]))) {
                        if (in == null) throw new ModError(R.string.mods_err_unreadable);
                        st.take(d[1], in);
                    }
                }
                return st.register(displayName);
            } catch (IOException | RuntimeException e) {
                st.discard();
                throw e;
            }
        }
    }

    /** One import in progress: a library folder per mod root found in the source. */
    private final class Staging {
        private final List<String> roots;
        private final File[] dirs;
        private final ModCore.Meta[] meta;
        private final int[] count;
        private final long[] bytes;
        private int unsupported;
        private ModCore.Meta topMeta;
        // true = natives/stm (RE3, RE4 and RE8)
        private final boolean re3 = GameContent.childCI(gameDir, "re3.exe") != null
                || GameContent.childCI(gameDir, "re4.exe") != null
                || GameContent.childCI(gameDir, "re8.exe") != null;

        Staging(List<String> names) throws IOException {
            roots = ModCore.roots(names, re3);
            if (roots.isEmpty()) {
                throw new ModError(R.string.mods_err_no_payload);
            }
            for (String n : names) if (ModCore.isUnsupported(n)) unsupported++;
            dirs = new File[roots.size()];
            meta = new ModCore.Meta[roots.size()];
            count = new int[roots.size()];
            bytes = new long[roots.size()];
        }

        final java.util.Map<String, byte[]> shots = new java.util.HashMap<>();

        private boolean isImage(String rel) {
            return rel != null && rel.indexOf('/') < 0 && rel.toLowerCase(java.util.Locale.ROOT).matches(".*\\.(png|jpe?g)");
        }

        boolean wants(String path) {
            for (String r : roots) if (isImage(ModCore.stripRoot(path, r))) return true;
            if (path.equals("modinfo.ini")) return true;
            for (String r : roots) {
                String rel = ModCore.stripRoot(path, r);
                if (rel != null && (rel.equals("modinfo.ini") || ModCore.isPayloadPath(rel, re3))) return true;
            }
            return false;
        }

        void take(String path, InputStream in) throws IOException {
            for (int i = 0; i < roots.size(); i++) {
                String rel = ModCore.stripRoot(path, roots.get(i));
                if (rel == null) continue;
                if (isImage(rel)) {
                    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[65536];
                    for (int n; b.size() <= 8 << 20 && (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
                    if (b.size() <= 8 << 20) shots.put(roots.get(i), b.toByteArray());
                    return;
                }
                if (rel.equals("modinfo.ini")) { meta[i] = ModCore.parseModInfo(readLimited(in)); return; }
                if (!ModCore.isPayloadPath(rel, re3) || ModCore.isUnsupported(rel)) continue;
                if (dirs[i] == null) dirs[i] = newModDir();
                File files = new File(dirs[i], "files");
                rel = ModCore.toGameTree(rel, re3);
                bytes[i] += writeEntry(in, files, rel);
                if (rel.endsWith(".pak") && !PakFile.isPak(new File(files, rel))) throw new ModError(R.string.mods_err_bad_pak, rel);
                count[i]++;
                return;
            }
            if (path.equals("modinfo.ini")) topMeta = ModCore.parseModInfo(readLimited(in));
        }

        ImportResult register(String displayName) throws IOException {
            ImportResult r = new ImportResult();
            List<Mod> all = readIndex();
            for (int i = 0; i < roots.size(); i++) {
                if (count[i] == 0) continue;
                ModCore.Meta info = meta[i] != null ? meta[i] : roots.size() == 1 && topMeta != null ? topMeta : new ModCore.Meta();
                Mod m = new Mod();
                m.id = dirs[i].getName();
                String folder = roots.get(i).substring(roots.get(i).lastIndexOf('/') + 1);
                m.name = !info.name.isEmpty() ? info.name
                        : roots.size() > 1 && !folder.isEmpty() ? folder : stripExt(displayName);
                if (m.name.isEmpty()) m.name = m.id;
                m.version = info.version;
                m.author = info.author;
                m.description = info.description;
                m.category = info.category;
                byte[] img = shots.get(roots.get(i));
                if (img != null) try (java.io.FileOutputStream o = new java.io.FileOutputStream(new File(dirs[i], "screenshot"))) { o.write(img); }
                m.files = count[i];
                m.bytes = bytes[i];
                m.unsupported = r.mods.isEmpty() ? unsupported : 0;
                all.add(m);
                r.mods.add(m);
            }
            if (r.mods.isEmpty()) throw new ModError(R.string.mods_err_no_payload);
            writeIndex(all);
            return r;
        }

        void discard() {
            for (File d : dirs) if (d != null) deleteRecursive(d);
        }
    }

    private void listTree(ContentResolver cr, Uri tree, String docId, String prefix, List<String[]> out, int depth) throws IOException {
        if (depth > 24) return;
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        List<String[]> dirs = new ArrayList<>();
        try (Cursor c = cr.query(kids, new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE }, null, null, null)) {
            if (c == null) throw new ModError(R.string.mods_err_unreadable);
            while (c.moveToNext()) {
                String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
                if (name == null) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) dirs.add(new String[] { id, name });
                else {
                    String rel = ModCore.cleanRel(prefix + name);
                    if (rel != null) out.add(new String[] { id, rel });
                }
            }
        }
        for (String[] d : dirs) listTree(cr, tree, d[0], prefix + d[1] + "/", out, depth + 1);
    }

    private File newModDir() throws IOException {
        root.mkdirs();
        String id = Long.toString(System.currentTimeMillis(), 36);
        File dir = new File(root, id);
        for (int i = 1; dir.exists(); i++) dir = new File(root, id + "-" + i);
        if (!new File(dir, "files").mkdirs()) throw new IOException("cannot create " + dir);
        return dir;
    }

    // ------------------------------------------------------------------ mod operations

    ApplyReport setEnabled(String id, boolean on) throws IOException {
        synchronized (LOCK) {
            List<Mod> all = readIndex();
            for (Mod m : all) if (m.id.equals(id)) m.enabled = on;
            writeIndex(all);
            return apply();
        }
    }

    /** Moves a mod in the load order by delta positions. Later entries override earlier ones. */
    ApplyReport move(String id, int delta) throws IOException {
        synchronized (LOCK) {
            List<Mod> all = readIndex();
            int i = -1;
            for (int k = 0; k < all.size(); k++) if (all.get(k).id.equals(id)) i = k;
            int j = i + delta;
            if (i < 0 || j < 0 || j >= all.size()) return apply();
            Mod m = all.remove(i);
            all.add(j, m);
            writeIndex(all);
            return apply();
        }
    }

    /** Fluffy's "Enable all" and "Uninstall all". */
    ApplyReport setAll(boolean on) throws IOException {
        synchronized (LOCK) {
            List<Mod> all = readIndex();
            for (Mod m : all) m.enabled = on;
            writeIndex(all);
            return apply();
        }
    }

    File screenshot(String id) { return new File(new File(root, id), "screenshot"); }

    ApplyReport delete(String id) throws IOException {
        synchronized (LOCK) {
            List<Mod> all = readIndex();
            List<Mod> keep = new ArrayList<>();
            for (Mod m : all) if (!m.id.equals(id)) keep.add(m);
            writeIndex(keep);
            ApplyReport r = apply();
            if (id != null && !id.isEmpty() && !id.contains("/") && !id.contains("..")) deleteRecursive(new File(root, id));
            return r;
        }
    }

    // ------------------------------------------------------------------ conflicts

    /** Every pair of installed mods (enabled or not) that replace the same game file, loose or inside a PAK. */
    List<Conflict> conflicts() {
        synchronized (LOCK) {
            List<Mod> all = readIndex();
            List<List<String>> per = new ArrayList<>();
            Map<String, String> names = new LinkedHashMap<>();
            for (Mod m : all) {
                java.util.Set<String> keys = new java.util.LinkedHashSet<>();
                for (String rel : filesOf(m)) {
                    if (!rel.endsWith(".pak")) {
                        String k = Long.toHexString(PakFile.pathHash(rel));
                        names.put(k, rel);
                        keys.add(k);
                        continue;
                    }
                    try {
                        for (long h : PakFile.open(source(m, rel)).entries.keySet()) keys.add(Long.toHexString(h));
                    } catch (IOException e) {
                        // unreadable PAK: no conflict information for it
                    }
                }
                per.add(new ArrayList<>(keys));
            }
            List<Conflict> out = new ArrayList<>();
            for (Map.Entry<String, List<String>> e : ModCore.sharedFiles(per).entrySet()) {
                String[] ij = e.getKey().split(":");
                Mod lo = all.get(Integer.parseInt(ij[0])), hi = all.get(Integer.parseInt(ij[1]));
                Conflict c = new Conflict();
                c.loserId = lo.id; c.loserName = lo.name;
                c.winnerId = hi.id; c.winnerName = hi.name;
                c.count = e.getValue().size();
                for (String k : e.getValue()) c.files.add(names.containsKey(k) ? names.get(k) : "PAK #" + k);
                c.active = lo.enabled && hi.enabled;
                out.add(c);
            }
            return out;
        }
    }

    private List<String> filesOf(Mod m) {
        List<String> rels = new ArrayList<>();
        collect(new File(new File(root, m.id), "files"), "", rels);
        java.util.Collections.sort(rels);
        return rels;
    }

    private File source(Mod m, String rel) { return new File(new File(new File(root, m.id), "files"), rel); }

    // ------------------------------------------------------------------ apply (library -> game)

    private static final String GAME = "game:";
    /** installed.json key of a patch PAK in the overlay. */
    private static final String PATCH = "patch:";

    /**
     * Makes the game match the enabled mods. Each mod's loose files are packed into a patch PAK of its own, placed after
     * the game's patches in load order, so the engine reads them in place of its own files. The game's files are never
     * edited (entries an older version switched off are restored first).
     */
    ApplyReport apply() throws IOException {
        synchronized (LOCK) {
            restorePaks();
            List<Mod> enabled = new ArrayList<>();
            for (Mod m : readIndex()) if (m.enabled) enabled.add(m);

            List<List<String>> loose = new ArrayList<>();
            for (Mod m : enabled) {
                List<String> rels = new ArrayList<>();
                for (String rel : filesOf(m)) if (!rel.endsWith(".pak")) rels.add(rel);
                loose.add(rels);
            }
            ModCore.Plan plan = ModCore.plan(loose);
            Map<String, String> prev = readInstalled();
            ApplyReport rep = new ApplyReport();
            rep.overridden = plan.overridden;

            // Earlier versions put their patches into the game folder: take those out. "owner|source|size" guards
            // against deleting a file the game brought since. Loose files they copied into the overlay go as well.
            java.util.Set<String> ours = new java.util.HashSet<>(); // our patches in the overlay
            for (Map.Entry<String, String> e : prev.entrySet()) {
                String key = e.getKey();
                if (key.startsWith(GAME)) {
                    File f = new File(gameDir, key.substring(GAME.length()));
                    String[] v = e.getValue().split("\\|");
                    if (f.isFile() && v.length == 3 && Long.toString(f.length()).equals(v[2]) && !f.delete())
                        throw new IOException("cannot remove " + f);
                } else if (key.startsWith(PATCH)) {
                    ours.add(key.substring(PATCH.length()));
                } else {
                    File f = new File(overlay, key);
                    if (f.isFile()) f.delete();
                    prune(f.getParentFile());
                }
            }

            File base = GameContent.childCI(gameDir, GameContent.BASE_PAK);
            if (base == null && !enabled.isEmpty()) throw new IOException(GameContent.BASE_PAK + " tidak ditemukan");
            int major = base == null ? 4 : PakFile.majorOf(base);

            java.util.Set<Long> game = new java.util.HashSet<>();
            StringBuilder stockInfo = new StringBuilder();
            boolean unreadable = false;
            for (File f : GameContent.stockPaks(gameDir, java.util.Collections.<String>emptySet())) {
                try {
                    PakFile p = PakFile.open(f);
                    stockInfo.append("PAK game ").append(f.getName()).append(": v").append(p.major).append(", flags=")
                             .append(p.flags).append(", ").append(p.entries.size()).append(" entri\n");
                    if (p.editable()) game.addAll(p.entries.keySet()); else unreadable = true;
                } catch (IOException e) {
                    unreadable = true;
                }
            }

            // one source per patch, lowest priority first
            List<File> sources = new ArrayList<>();
            List<Integer> owners = new ArrayList<>();
            for (int i = 0; i < enabled.size(); i++) {
                Mod m = enabled.get(i);
                for (String rel : filesOf(m)) if (rel.endsWith(".pak")) { sources.add(source(m, rel)); owners.add(i); }
                List<String> names = new ArrayList<>();
                List<File> files = new ArrayList<>();
                boolean convert = texturesToConvert(loose.get(i), game);
                for (String rel : loose.get(i)) {
                    if (plan.winner.get(rel) != i) continue;
                    File file = source(m, rel);
                    String target = convert ? rtTexture(rel, game) : null;
                    if (target != null) {
                        File out = new File(new File(root, m.id), "converted/" + target);
                        if (convertTexture(file, out)) {
                            names.add(target);
                            files.add(out);
                            continue;
                        }
                    }
                    names.add(gameName(rel, game));
                    files.add(file);
                }
                if (names.isEmpty()) continue;
                // the name follows the file list, so a changed list is built and installed again
                File pak = new File(new File(root, m.id), "loose-" + major + "-" + Integer.toHexString(names.hashCode()) + ".pak");
                if (!pak.isFile()) {
                    File[] old = pak.getParentFile().listFiles((d, k) -> k.startsWith("loose-"));
                    if (old != null) for (File o : old) o.delete();
                    File part = new File(pak.getPath() + ".part");
                    PakFile.write(part, major, names, files);
                    if (!part.renameTo(pak)) throw new IOException("cannot write " + pak);
                }
                sources.add(pak);
                owners.add(i);
                rep.active += names.size();
            }

            // The patches go into the overlay, never into the game folder: the runtime opens an overlay file in place
            // of a game path of the same name, so the game finds them as the patches following its own.
            Map<String, String> now = new LinkedHashMap<>();
            for (String name : ours) now.put(PATCH + name, prev.get(PATCH + name));

            int first = GameContent.nextPatch(gameDir, java.util.Collections.<String>emptySet());
            java.util.Set<String> placed = new java.util.HashSet<>();
            if (!sources.isEmpty() && !overlay.isDirectory() && !overlay.mkdirs())
                throw new IOException("cannot create " + overlay);
            for (int i = 0; i < sources.size(); i++) {
                File src = sources.get(i);
                String name = GameContent.patchName(first + i);
                File dst = new File(overlay, name);
                String value = enabled.get(owners.get(i)).id + "|" + src.getName().replace('|', '_') + "|" + src.length();
                if (!(dst.isFile() && dst.length() == src.length() && value.equals(now.get(PATCH + name)))) {
                    File part = new File(dst.getPath() + ".part");
                    try (InputStream in = new java.io.FileInputStream(src)) { copy(in, part); }
                    // record first, then the name: a crash never leaves an unrecorded patch
                    now.put(PATCH + name, value);
                    writeInstalled(merge(prev, now));
                    if (dst.exists() && !dst.delete()) throw new IOException("cannot replace " + dst);
                    if (!part.renameTo(dst)) throw new IOException("cannot write " + dst);
                }
                placed.add(name);
                rep.paks++;
            }
            for (String name : ours) {
                if (placed.contains(name)) continue;
                new File(overlay, name).delete();
                now.remove(PATCH + name);
            }
            writeInstalled(now);
            check(enabled, sources, owners, game, stockInfo.toString(), unreadable, rep);
            return rep;
        }
    }

    private static Map<String, String> merge(Map<String, String> a, Map<String, String> b) {
        Map<String, String> m = new LinkedHashMap<>(a);
        m.putAll(b);
        return m;
    }

    /** Known file format versions per type, over all RE Engine builds. */
    private static final Map<String, long[]> VERSIONS = new HashMap<>();
    static {
        VERSIONS.put("tex", new long[] { 8, 10, 11, 30, 34, 35, 143221013L, 190820018L });
        VERSIONS.put("mesh", new long[] { 32, 1808282334L, 1808312334L, 1902042334L, 2008058288L, 2101050001L,
                2109108288L, 2109148288L, 220128762L, 221108797L });
        VERSIONS.put("mdf2", new long[] { 6, 10, 13, 19, 21, 32 });
        VERSIONS.put("msg", new long[] { 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 67305745L });
    }
    private static final java.util.regex.Pattern VERSIONED =
            java.util.regex.Pattern.compile("^natives/(?:x64|stm)/(.*\\.(tex|mesh|mdf2|msg))\\.\\d+(\\..*)?$");

    /** Where the game keeps a file the mod names differently: another folder or format version. */
    private static void probe(String rel, java.util.Set<Long> game, java.util.Set<String> found) {
        java.util.regex.Matcher x = VERSIONED.matcher(rel);
        if (!x.matches()) return;
        String tail = x.group(3) == null ? "" : x.group(3);
        for (String tree : new String[] { "natives/stm/", "natives/x64/" })
            for (long v : VERSIONS.get(x.group(2)))
                if (game.contains(PakFile.pathHash(tree + x.group(1) + "." + v + tail)))
                    found.add(tree + "*." + x.group(2) + "." + v);
    }

    /** Which mods replace something the game has; shown in the mod screen and written to mods/report.txt. */
    private void check(List<Mod> enabled, List<File> sources, List<Integer> owners, java.util.Set<Long> game,
                       String paks, boolean unreadable, ApplyReport rep) throws IOException {
        StringBuilder s = new StringBuilder(paks);
        for (int i = 0; i < enabled.size(); i++) {
            Mod m = enabled.get(i);
            int total = 0, hit = 0, looked = 0;
            StringBuilder files = new StringBuilder();
            for (int k = 0; k < sources.size(); k++) {
                if (owners.get(k) != i) continue;
                files.append(" [").append(sources.get(k).getName()).append(']');
                try {
                    for (Long h : PakFile.open(sources.get(k)).entries.keySet()) { total++; if (game.contains(h)) hit++; }
                } catch (IOException ignored) { }
            }
            // the game may hold the same files under another format version: say which
            java.util.Set<String> other = new java.util.TreeSet<>();
            boolean model = false;
            int converted = 0;
            for (String rel : filesOf(m)) model |= rel.contains(".mesh.") || rel.contains(".mdf2.");
            if (texturesToConvert(filesOf(m), game))
                for (String rel : filesOf(m)) if (rtTexture(rel, game) != null) converted++;
            for (String rel : filesOf(m))
                if (!rel.endsWith(".pak") && !game.contains(PakFile.pathHash(gameName(rel, game))) && ++looked <= 40)
                    probe(rel, game, other);
            s.append(m.name).append(files).append(": ").append(total).append(" file, cocok dengan game: ").append(hit);
            if (hit == 0 && total > 0 && !unreadable) {
                s.append(" (tidak akan berpengaruh: mod untuk versi game lain)");
                rep.noMatch.add(m.name);
            }
            if (converted > 0 && hit > 0) s.append(" (").append(converted).append(" tekstur non-RT dikonversi, percobaan)");
            if (model && !other.isEmpty()) s.append(" (model/material non-RT tidak bisa dikonversi: pakai data game dx11_non-rt atau mod versi RT)");
            s.append('\n');
            if (!other.isEmpty()) s.append("  game memakai file ini sebagai: ").append(other).append('\n');
        }
        writeAtomic(new File(root, "report.txt"), s.toString());
        rep.detail = s.toString().trim();
    }

    private static final String NONRT_TEX = ".tex.190820018";

    /** The ray-tracing name of a non-RT RE3 texture, when the game has that file under it; else null. */
    private static String rtTexture(String rel, java.util.Set<Long> game) {
        int at = rel.indexOf(NONRT_TEX);
        if (at < 0 || game.contains(PakFile.pathHash(gameName(rel, game)))) return null;
        String rt = gameName(rel.substring(0, at) + ".tex.34" + rel.substring(at + NONRT_TEX.length()), game);
        return game.contains(PakFile.pathHash(rt)) ? rt : null;
    }

    /**
     * Only a mod of textures alone is converted. Models and materials changed their layout in the ray-tracing update and
     * are not converted, and textures without the model they were made for would look broken.
     */
    private static boolean texturesToConvert(List<String> rels, java.util.Set<Long> game) {
        boolean any = false;
        for (String rel : rels) {
            if (rel.contains(".mesh.") || rel.contains(".mdf2.")) return false;
            any |= rtTexture(rel, game) != null;
        }
        return any;
    }

    /**
     * .tex.190820018 to .tex.34: the version, the mip count now stored as the size of one image's mip headers, eight more
     * header bytes, and therefore mip data eight bytes further on. False when the file is not laid out as expected.
     */
    private boolean convertTexture(File in, File out) throws IOException {
        byte[] b = readAll(in);
        if (b.length < 0x30) return false;
        java.nio.ByteBuffer src = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int mips = b[14] & 0xFF, images = b[15] & 0xFF, table = 32 + mips * images * 16;
        if (src.getInt(0) != 0x00584554 || src.getInt(4) != 190820018 || mips < 1 || mips > 15 || images < 1
                || table > b.length) return false;
        for (int i = 32; i < table; i += 16) {
            long off = src.getLong(i), size = src.getInt(i + 12) & 0xFFFFFFFFL;
            if (off < table || off + size > b.length) return false;
        }
        java.nio.ByteBuffer t = java.nio.ByteBuffer.allocate(b.length + 8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        t.put(b, 0, 32);
        t.putInt(4, 34).put(14, (byte) images).put(15, (byte) (mips * 16));
        t.putShort(32, (short) 0).putShort(34, (short) 0).putShort(36, (short) 7).putShort(38, (short) 1);
        t.position(40);
        t.put(b, 32, b.length - 32);
        for (int i = 40; i < table + 8; i += 16) t.putLong(i, t.getLong(i) + 8);
        File dir = out.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(out)) { o.write(t.array()); }
        return true;
    }

    /** Mods name the platform folder natives/x64 or natives/stm; use the one the game itself has this file in. */
    private static String gameName(String rel, java.util.Set<Long> game) {
        if (game.contains(PakFile.pathHash(rel))) return rel;
        String other = rel.startsWith("natives/x64/") ? "natives/stm/" + rel.substring(12)
                : rel.startsWith("natives/stm/") ? "natives/x64/" + rel.substring(12) : rel;
        return game.contains(PakFile.pathHash(other)) ? other : rel;
    }

    private void restorePaks() throws IOException {
        if (!journalFile.isFile()) return;
        try {
            // not readText(): the journal of a large mod set exceeds the info-file limit
            JSONArray a = new JSONArray(new String(readAll(journalFile), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length(); i++) {
                JSONArray e = a.getJSONArray(i);
                PakFile.restore(new File(e.getString(0)), e.getLong(1), unhex(e.getString(2)));
            }
        } catch (JSONException e) {
            throw new IOException("damaged mod journal " + journalFile, e);
        }
        if (!journalFile.delete()) throw new IOException("cannot delete " + journalFile);
    }

    private static byte[] readAll(File f) throws IOException {
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(f))) {
            byte[] b = new byte[(int) f.length()];
            in.readFully(b);
            return b;
        }
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    private static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private void prune(File dir) {
        while (dir != null && !dir.equals(overlay) && dir.getPath().startsWith(overlay.getPath())) {
            String[] kids = dir.list();
            if (kids == null || kids.length > 0 || !dir.delete()) return;
            dir = dir.getParentFile();
        }
    }

    private static void collect(File dir, String prefix, List<String> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) collect(f, prefix + f.getName() + "/", out);
            else out.add(prefix + f.getName());
        }
    }

    // ------------------------------------------------------------------ io helpers

    private static long writeEntry(InputStream in, File filesDir, String rel) throws IOException {
        File dst = new File(filesDir, rel);
        String base = filesDir.getCanonicalPath() + File.separator;
        if (!dst.getCanonicalPath().startsWith(base)) throw new IOException("unsafe path " + rel);   // zip-slip guard
        return copy(in, dst);
    }

    private static long copy(InputStream in, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
        long n = 0;
        byte[] buf = new byte[1 << 16];
        try (OutputStream out = new FileOutputStream(dst)) {
            int r;
            while ((r = in.read(buf)) > 0) { out.write(buf, 0, r); n += r; }
        }
        return n;
    }

    private static String readLimited(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int r;
        while ((r = in.read(buf)) > 0) {
            if (bo.size() + r > MAX_INFO) { bo.write(buf, 0, MAX_INFO - bo.size()); break; }
            bo.write(buf, 0, r);
        }
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeAtomic(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) throw new IOException("cannot write " + f);
    }

    static void deleteRecursive(File f) {
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteRecursive(k);
        f.delete();
    }

    private static String stripExt(String n) {
        if (n == null) return "";
        int dot = n.lastIndexOf('.');
        return (dot > 0 ? n.substring(0, dot) : n).trim();
    }

    static String humanSize(long b) {
        if (b >= 1L << 30) return String.format(Locale.ROOT, "%.2f GB", b / (double) (1L << 30));
        if (b >= 1L << 20) return String.format(Locale.ROOT, "%.1f MB", b / (double) (1L << 20));
        return String.format(Locale.ROOT, "%d KB", Math.max(1, b >> 10));
    }
}
