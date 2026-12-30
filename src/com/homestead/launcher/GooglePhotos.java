package com.homestead.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The photos of Google Photos albums shared by link, one after the other, as the background.
 *
 * Google's own interface for photo frames (the Ambient API) is only open to companies in its
 * partner programme, so this asks for the album as its share page does in a browser that is
 * not signed in: 300 photos at a time, from the newest to the oldest. None of that is
 * documented: if Google changes it, the photos already on the TV stay in use and Settings
 * says that the album could not be read.
 *
 * An album can hold tens of thousands of photos. Their addresses go into a file, a line each,
 * and the next photo is a line picked at random from it, so the list is never in memory.
 *
 * The links are private (whoever has one can see the album), so they are never logged.
 */
final class GooglePhotos {
    static final String ID = "gphotos";

    private static final String TAG = "Homestead";
    private static final String PREFS = "google_photos";
    private static final String DIR = "gphotos";
    private static final String LIST = "gphotos.txt";
    private static final int MAX_PAGE = 4 * 1024 * 1024;
    private static final int MAX_IMAGE = 16 * 1024 * 1024;
    /** A little under a minute, so the home screen's once-a-minute tick always finds it due. */
    private static final long EACH_MS = 50L * 1000L;
    /** How often the album is read again, for photos added to it or taken out. */
    private static final long LIST_MS = 24L * 60L * 60L * 1000L;
    /** Between two pages of an album, and the most pages read of one (300 photos each). */
    private static final long PAGE_PAUSE_MS = 200L;
    private static final int MAX_PAGES = 400;
    /** After a failure. */
    private static final long RETRY_MS = 10L * 60L * 1000L;
    /** Photos kept on the TV, about 0.5 MB each: enough to go on without a connection. */
    private static final int KEEP = 40;
    private static final int W = 1920, H = 1080;

    private static final String IMAGES = "https://lh3.googleusercontent.com/";
    private static final Pattern PHOTO = Pattern.compile("pw/[A-Za-z0-9_-]+");
    /** The album's id and the key of its share link, in the address the short link leads to. */
    private static final Pattern SHARE = Pattern.compile(
            "/share/([A-Za-z0-9_-]+)\\?(?:[^#]*&)?key=([A-Za-z0-9_-]+)");
    /** On an entry that is a video. */
    private static final String VIDEO = "76647426";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Random RANDOM = new Random();

    // Main thread only, like BingWallpaper's.
    private static boolean busy;
    /** The albums are being read, which goes on after the first photo is up. */
    private static boolean reading;
    private static final List<Runnable> done = new ArrayList<Runnable>();
    /** File names of the last few shown, so none comes back straight away. Worker thread only. */
    private static final List<String> recent = new ArrayList<String>();

    private GooglePhotos() { }

    static boolean chosen(Context c) { return ID.equals(Prefs.backgroundId(c)); }

    static boolean linked(Context c) { return Prefs.photoAlbums(c).length() > 0; }

    /** The album is being read or a photo is on its way. Main thread. */
    static boolean busy() { return busy; }

    /** How many photos the albums hold, as last read; 0 before the first time. */
    static int count(Context c) { return current(c) ? sp(c).getInt("count", 0) : 0; }

    /** The last reading of the albums failed. */
    static boolean failed(Context c) { return sp(c).getBoolean("failed", false); }

    /** The photo to show, or null while there is none. */
    static File file(Context c) {
        String name = sp(c).getString("file", "");
        if (name.length() == 0 || !linked(c)) return null;
        File f = new File(dir(c), name);
        return f.isFile() && f.length() > 0 ? f : null;
    }

    /**
     * When the photo to show was taken, as its place's clock showed it: ms to be read as UTC.
     * Long.MIN_VALUE when it is not known. It is part of the copy's name (see nameOf).
     */
    static long taken(Context c) {
        String name = sp(c).getString("file", "");
        int from = name.indexOf('_'), to = name.lastIndexOf('.');
        if (from < 0 || to < from) return Long.MIN_VALUE;
        try {
            return Long.parseLong(name.substring(from + 1, to));
        } catch (NumberFormatException e) {
            return Long.MIN_VALUE;
        }
    }

    /** Other links were entered: forget the photos of the old ones. Main thread. */
    static void linksChanged(Context c) {
        File[] all = dir(c).listFiles();
        if (all != null) for (File f : all) f.delete();
        list(c).delete();
        sp(c).edit().clear().apply();
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static File dir(Context c) { return new File(c.getFilesDir(), DIR); }

    /** The albums' photos, a line each: address, width, height, time taken, time zone. */
    private static File list(Context c) { return new File(c.getFilesDir(), LIST); }

    /** The list held was read from the links set now. */
    private static boolean current(Context c) {
        return Prefs.photoAlbums(c).equals(sp(c).getString("links", "")) && list(c).length() > 0;
    }

    /**
     * Bring the next photo when the one shown has had its minute, and read the albums again
     * when that is due; onDone runs on the main thread when either has happened. Nothing is
     * sent unless this is the chosen background and a link is set. force: read the albums
     * now, whatever the last attempt did. Main thread.
     */
    static void refresh(Context context, final boolean force, Runnable onDone) {
        final Context c = context.getApplicationContext();
        if (!chosen(c) || !linked(c)) return;
        if (busy) {
            if (onDone != null) done.add(onDone);
            return;
        }
        final SharedPreferences p = sp(c);
        final long now = System.currentTimeMillis();
        // Twice as long after every failure in a row, as a large album is 14 MB to read.
        long wait = Math.min(RETRY_MS << Math.min(p.getInt("fails", 0), 8), LIST_MS / 4L);
        boolean waiting = Math.abs(now - p.getLong("attempt", 0L)) < wait;
        final boolean readList = !reading && (force || !waiting
                && (!current(c) || failed(c)
                || Math.abs(now - p.getLong("read", 0L)) >= LIST_MS));
        final boolean next = file(c) == null ? force || !waiting
                : Math.abs(now - p.getLong("shown", 0L)) >= EACH_MS;
        if (!readList && !next) return;
        if (onDone != null) done.add(onDone);
        busy = true;
        if (readList) reading = true;
        final String links = Prefs.photoAlbums(c);
        new Thread(new Runnable() {
            public void run() {
                Reading albums = null;
                try {
                    if (readList) {
                        try {
                            Reading r = new Reading(c, p, links);
                            r.start();
                            albums = r;
                        } catch (Exception e) {
                            // What was read before still holds.
                            if (!current(c)) throw e;
                            note(p, e, now);
                        }
                    }
                    showNext(c, p, now);
                } catch (Throwable t) {
                    note(p, t, now);
                }
                MAIN.post(new Runnable() {
                    public void run() {
                        busy = false;
                        // The links were changed while this ran: what it saved belongs to the
                        // old ones.
                        if (!links.equals(Prefs.photoAlbums(c))) linksChanged(c);
                        // A copy: a callback may ask again, which adds to the list.
                        List<Runnable> waitingFor = new ArrayList<Runnable>(done);
                        done.clear();
                        for (Runnable r : waitingFor) {
                            try { r.run(); } catch (Throwable ignored) { }
                        }
                    }
                });
                if (!readList) return;
                // The rest of a large album takes a minute or two; photos are shown meanwhile.
                if (albums != null) {
                    try {
                        albums.finish();
                    } catch (Throwable t) {
                        note(p, t, now);
                    }
                }
                MAIN.post(new Runnable() {
                    public void run() {
                        reading = false;
                        if (links.equals(Prefs.photoAlbums(c))) return;
                        linksChanged(c);
                        refresh(c, true, null);
                    }
                });
            }
        }, "homestead-google-photos").start();
    }

    /** Only the kind of failure is logged: a message can hold the album's address. */
    private static void note(SharedPreferences p, Throwable t, long now) {
        Log.w(TAG, "Google Photos not updated: " + t.getClass().getSimpleName()
                + (t instanceof PhotoException ? " " + t.getMessage() : ""));
        // Failed means read the album again after a while, however new the list is. A TV that
        // has just started has no network, and may think it is another year.
        p.edit().putLong("attempt", now).putInt("fails", p.getInt("fails", 0) + 1)
                .putBoolean("failed", true).apply();
    }

    /** A failure whose message is safe to log. */
    private static final class PhotoException extends IOException {
        PhotoException(String m) { super(m); }
    }

    /** One pass over the linked albums, which ends in a new list. Worker thread. */
    private static final class Reading {
        private final Context c;
        private final SharedPreferences p;
        private final String links;
        private final File part;
        /** Per album: its id, its key and the page to read next, null after the last one. */
        private final List<String[]> albums = new ArrayList<String[]>();
        private final StringBuilder lines = new StringBuilder();
        private int found;

        Reading(Context c, SharedPreferences p, String links) {
            this.c = c;
            this.p = p;
            this.links = links;
            this.part = new File(list(c).getPath() + ".part");
        }

        /** The newest photos of every album; with no list for these links yet, they are one. */
        void start() throws IOException, JSONException {
            IOException failure = null;
            for (String link : links.split("\\s+")) {
                try {
                    String[] album = album(link);
                    page(album);
                    albums.add(album);
                } catch (IOException e) {
                    // One album of several may be gone; the others still count.
                    failure = e;
                }
            }
            if (found == 0) {
                throw failure != null ? failure : new PhotoException("no photos in the album");
            }
            part.delete();
            save();
            if (!current(c)) publish(false);
        }

        /** The other pages. If one cannot be read, what there is so far is used for now. */
        void finish() throws IOException, JSONException {
            boolean first = p.getLong("read", 0L) == 0L;
            try {
                for (String[] album : albums) {
                    for (int n = 1; album[2] != null && n < MAX_PAGES; n++) {
                        // Other links were entered meanwhile.
                        if (!links.equals(Prefs.photoAlbums(c))) { part.delete(); return; }
                        android.os.SystemClock.sleep(PAGE_PAUSE_MS);
                        page(album);
                        if (lines.length() > 200000) save();
                    }
                }
                save();
            } catch (Exception e) {
                if (!first) { part.delete(); throw e; }
                save();
                publish(false);
                p.edit().putLong("attempt", System.currentTimeMillis())
                        .putInt("fails", p.getInt("fails", 0) + 1).apply();
                Log.w(TAG, "Google Photos: stopped early, " + e.getClass().getSimpleName());
                return;
            }
            publish(true);
        }

        /** Follows a share link to the album's own address, which holds its id and key. */
        private String[] album(String link) throws IOException {
            URL url = allowed(new URL(link), false);
            for (int redirects = 0; redirects < 5; redirects++) {
                Matcher m = SHARE.matcher(url.getFile());
                if (m.find()) return new String[] { m.group(1), m.group(2), null };
                HttpURLConnection connection = open(url);
                try {
                    int code = connection.getResponseCode();
                    String location = connection.getHeaderField("Location");
                    if (code < 300 || code >= 400 || location == null) {
                        throw new PhotoException(code == 200 ? "not an album's share link"
                                : "HTTP " + code);
                    }
                    url = allowed(new URL(url, location), false);
                } finally {
                    connection.disconnect();
                }
            }
            throw new PhotoException("too many redirects");
        }

        /** Reads the album's next page into lines, and what page follows it into album[2]. */
        private void page(String[] album) throws IOException, JSONException {
            String args = new JSONArray().put(album[0])
                    .put(album[2] == null ? JSONObject.NULL : album[2])
                    .put(JSONObject.NULL).put(album[1]).toString();
            String ask = new JSONArray().put(new JSONArray().put(new JSONArray()
                    .put("snAcKc").put(args).put(JSONObject.NULL).put("generic"))).toString();
            String answer = new String(fetch(new URL("https://photos.google.com/_/PhotosUi/data/"
                    + "batchexecute?rpcids=snAcKc"), MAX_PAGE, false,
                    ("f.req=" + URLEncoder.encode(ask, "UTF-8")).getBytes("UTF-8")), "UTF-8");
            JSONArray data = null;
            for (String line : answer.split("\n")) {
                if (!line.startsWith("[[")) continue;
                JSONArray parts = new JSONArray(line);
                for (int i = 0; i < parts.length() && data == null; i++) {
                    JSONArray one = parts.optJSONArray(i);
                    if (one != null && "wrb.fr".equals(one.optString(0)) && !one.isNull(2)) {
                        data = new JSONArray(one.getString(2));
                    }
                }
            }
            if (data == null) throw new PhotoException("the album cannot be read");
            JSONArray items = data.optJSONArray(1);
            for (int i = 0; items != null && i < items.length(); i++) add(items.optJSONArray(i));
            String next = data.isNull(2) ? "" : data.optString(2);
            album[2] = next.length() == 0 || next.equals(album[2]) ? null : next;
        }

        /** A photo: id, [address, width, height, ...], time taken (UTC), ..., time zone. */
        private void add(JSONArray item) throws IOException {
            JSONArray image = item == null ? null : item.optJSONArray(1);
            if (image == null || item.isNull(2)) return;
            JSONObject more = item.optJSONObject(item.length() - 1);
            if (more != null && more.has(VIDEO)) return;
            String at = image.optString(0);
            int w = image.optInt(1), h = image.optInt(2);
            if (!at.startsWith(IMAGES) || w <= 0 || h <= 0) return;
            at = at.substring(IMAGES.length());
            if (!PHOTO.matcher(at).matches()) return;
            lines.append(at).append(' ').append(w).append(' ').append(h).append(' ')
                    .append(item.optLong(2)).append(' ').append(item.optLong(4)).append('\n');
            found++;
        }

        private void save() throws IOException {
            Writer out = new OutputStreamWriter(new FileOutputStream(part, true), "UTF-8");
            try { out.write(lines.toString()); } finally { out.close(); }
            lines.setLength(0);
        }

        private void publish(boolean whole) throws IOException {
            if (!links.equals(Prefs.photoAlbums(c))) { part.delete(); return; }
            File to = list(c);
            if (whole) {
                if (!part.renameTo(to)) throw new PhotoException("could not save the list");
            } else {
                // The part goes on growing, so the list is a copy of it as it is now.
                File copy = new File(to.getPath() + ".new");
                InputStream in = new java.io.FileInputStream(part);
                FileOutputStream out = new FileOutputStream(copy);
                try {
                    byte[] buffer = new byte[16384];
                    int n;
                    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                } finally {
                    in.close();
                    out.close();
                }
                if (!copy.renameTo(to)) throw new PhotoException("could not save the list");
            }
            SharedPreferences.Editor e = p.edit().putString("links", links).putInt("count", found)
                    .putBoolean("failed", false).remove("attempt").remove("list");
            if (whole) e.putLong("read", System.currentTimeMillis()).remove("fails");
            else e.remove("read");
            e.apply();
            Log.i(TAG, "Google Photos: " + found + " photos" + (whole ? "" : " so far"));
        }
    }

    /** A photo from anywhere in the list: the line after a random place in the file. */
    private static String pick(File list) throws IOException {
        RandomAccessFile in = new RandomAccessFile(list, "r");
        try {
            in.seek((long) (RANDOM.nextDouble() * in.length()));
            in.readLine();
            String line = in.readLine();
            if (line == null) {
                in.seek(0);
                line = in.readLine();
            }
            if (line == null || line.split(" ").length != 5) throw new PhotoException("a bad list");
            return line;
        } finally {
            in.close();
        }
    }

    /**
     * Put another photo in place: any of the album's except the last few shown, from the
     * TV's own copies when it is already there. When none can be fetched, one of the copies.
     */
    private static void showNext(Context c, SharedPreferences p, long now) throws IOException {
        File list = list(c);
        if (list.length() == 0) throw new PhotoException("no photos known yet");
        int skip = Math.min(recent.size(), p.getInt("count", 0) / 2);
        List<String> last = new ArrayList<String>(
                recent.subList(recent.size() - skip, recent.size()));
        File dir = dir(c);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new PhotoException("no room for photos");
        IOException failure = null;
        boolean gone = false;
        for (int tries = 0; tries < 3; tries++) {
            String photo = pick(list);
            for (int i = 0; i < 20 && last.contains(nameOf(photo)); i++) photo = pick(list);
            try {
                File f = new File(dir, nameOf(photo));
                if (!f.isFile() || f.length() == 0) download(photo, f);
                show(p, f, now);
                trim(dir, f);
                return;
            } catch (IOException e) {
                failure = e;
                if (e instanceof PhotoException && e.getMessage().startsWith("HTTP 4")) gone = true;
            }
        }
        // Addresses do not last for ever: read the album again at the next chance.
        SharedPreferences.Editor e = p.edit().putLong("attempt", now);
        if (gone) e.remove("read");
        e.apply();
        File[] kept = dir.listFiles();
        if (kept != null && kept.length > 0) {
            show(p, kept[RANDOM.nextInt(kept.length)], now);
            return;
        }
        throw failure != null ? failure : new PhotoException("no photo to show");
    }

    private static void show(SharedPreferences p, File f, long now) {
        p.edit().putString("file", f.getName()).putLong("shown", now).apply();
        recent.remove(f.getName());
        recent.add(f.getName());
        if (recent.size() > KEEP) recent.remove(0);
    }

    /**
     * A file name for a photo: a number made from its address, which is long and different for
     * every photo, then when it was taken by its place's clock.
     */
    private static String nameOf(String photo) {
        String[] f = photo.split(" ");
        long h = 1125899906842597L;
        for (int i = 0; i < f[0].length(); i++) h = 31L * h + f[0].charAt(i);
        return Long.toHexString(h) + "_" + (Long.parseLong(f[3]) + Long.parseLong(f[4])) + ".jpg";
    }

    /** Drop the oldest copies past KEEP, never the one on screen. */
    private static void trim(File dir, File shown) {
        File[] all = dir.listFiles();
        if (all == null || all.length <= KEEP) return;
        Arrays.sort(all, new Comparator<File>() {
            public int compare(File a, File b) {
                return Long.compare(a.lastModified(), b.lastModified());
            }
        });
        for (int i = 0; i < all.length - KEEP; i++) if (!all[i].equals(shown)) all[i].delete();
    }

    /**
     * Fetch a photo at the screen's size. A wide one is cropped to fill the screen (Google
     * does it, so nothing larger is sent). An upright one would lose most of itself that way,
     * heads included: it is fetched whole and set on a soft, darkened copy of itself.
     */
    private static void download(String photo, File dest) throws IOException {
        String[] f = photo.split(" ");
        boolean upright = Integer.parseInt(f[2]) >= Integer.parseInt(f[1]);
        byte[] bytes = fetch(new URL(IMAGES + f[0] + "=w" + W + "-h" + H + (upright ? "" : "-c")),
                MAX_IMAGE, true, null);
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        if (o.outWidth < 100 || o.outHeight < 100) throw new PhotoException("not a usable photo");
        File part = new File(dest.getPath() + ".part");
        FileOutputStream out = new FileOutputStream(part);
        boolean saved = false;
        try {
            if (upright) {
                Bitmap whole = onItself(bytes);
                saved = whole.compress(Bitmap.CompressFormat.JPEG, 90, out);
                whole.recycle();
            } else {
                out.write(bytes);
                saved = true;
            }
            out.close();
            saved = saved && part.renameTo(dest);
        } finally {
            try { out.close(); } catch (IOException ignored) { }
            if (!saved) part.delete();
        }
        if (!saved) throw new PhotoException("could not save a photo");
    }

    private static Bitmap onItself(byte[] bytes) throws IOException {
        Bitmap src = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (src == null) throw new PhotoException("not a usable photo");
        int w = src.getWidth(), h = src.getHeight();
        Paint smooth = new Paint(Paint.FILTER_BITMAP_FLAG);
        // A band of the photo in the screen's shape, blurred while it is small, which costs
        // next to nothing, and stretched back.
        int bandH = Math.min(h, w * H / W);
        int sw = 128, sh = 72;
        Bitmap band = Bitmap.createScaledBitmap(
                Bitmap.createBitmap(src, 0, (h - bandH) / 2, w, bandH), sw, sh, true);
        int[] px = new int[sw * sh];
        band.getPixels(px, 0, sw, 0, 0, sw, sh);
        // Three passes of plain averaging come close to a true, soft blur.
        for (int pass = 0; pass < 3; pass++) {
            px = averaged(px, sw, sh, 7);
            px = averaged(px, sh, sw, 7);
        }
        Bitmap soft = Bitmap.createBitmap(px, sw, sh, Bitmap.Config.ARGB_8888);
        Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawBitmap(soft, null, new Rect(0, 0, W, H), smooth);
        canvas.drawColor(Color.argb(0x66, 0, 0, 0));
        float s = Math.min((float) W / w, (float) H / h);
        int dw = Math.round(w * s), dh = Math.round(h * s);
        int x = (W - dw) / 2, y = (H - dh) / 2;
        canvas.drawBitmap(src, null, new Rect(x, y, x + dw, y + dh), smooth);
        src.recycle();
        return out;
    }

    /**
     * Every pixel averaged with its neighbours up to r to the left and right. The answer lies
     * on its side (rows and columns swapped), so a second call does the other direction and
     * turns it back.
     */
    private static int[] averaged(int[] px, int w, int h, int r) {
        int[] out = new int[px.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int red = 0, green = 0, blue = 0;
                for (int i = x - r; i <= x + r; i++) {
                    int p = px[y * w + Math.max(0, Math.min(w - 1, i))];
                    red += (p >> 16) & 0xFF;
                    green += (p >> 8) & 0xFF;
                    blue += p & 0xFF;
                }
                int n = 2 * r + 1;
                out[x * h + y] = Color.rgb(red / n, green / n, blue / n);
            }
        }
        return out;
    }

    /** HTTPS to Google Photos only, for every address and every redirect. */
    private static URL allowed(URL u, boolean image) throws IOException {
        String host = u.getHost().toLowerCase(Locale.US);
        boolean known = image ? host.equals("lh3.googleusercontent.com")
                : host.equals("photos.app.goo.gl") || host.equals("photos.google.com");
        if (!"https".equals(u.getProtocol()) || !known || u.getUserInfo() != null
                || (u.getPort() != -1 && u.getPort() != 443)) {
            throw new PhotoException("not a Google Photos address");
        }
        return u;
    }

    private static HttpURLConnection open(URL url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("User-Agent", "Homestead/2 photo album");
        return connection;
    }

    /** body: what to send, for a question to Google Photos; null to just fetch the address. */
    private static byte[] fetch(URL address, int limit, boolean image, byte[] body)
            throws IOException {
        URL url = allowed(address, image);
        for (int redirects = 0; redirects < 5; redirects++) {
            HttpURLConnection connection = open(url);
            try {
                if (body != null) {
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type",
                            "application/x-www-form-urlencoded;charset=UTF-8");
                    connection.setFixedLengthStreamingMode(body.length);
                    java.io.OutputStream out = connection.getOutputStream();
                    try { out.write(body); } finally { out.close(); }
                }
                int code = connection.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || body != null) throw new PhotoException("invalid redirect");
                    url = allowed(new URL(url, location), image);
                    continue;
                }
                if (code != 200) throw new PhotoException("HTTP " + code);
                String type = connection.getContentType();
                if (image && (type == null || !type.toLowerCase(Locale.US).startsWith("image/"))) {
                    throw new PhotoException("a page instead of a photo");
                }
                InputStream in = connection.getInputStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try {
                    byte[] buffer = new byte[16384];
                    int n, total = 0;
                    while ((n = in.read(buffer)) != -1) {
                        total += n;
                        if (total > limit) throw new PhotoException("too large");
                        out.write(buffer, 0, n);
                    }
                    return out.toByteArray();
                } finally {
                    try { in.close(); } catch (Throwable ignored) { }
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new PhotoException("too many redirects");
    }
}
