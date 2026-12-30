package ro.talktext;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.GZIPInputStream;

/**
 * Speech recognition on the phone: tinyasr (Romanian model ro-sq, Russian model en-ru-uk) and tinylid, which tells
 * Romanian from Russian. Models ship gzipped in the APK (assets/asr) and are unpacked once into the app's files.
 * Loaded models stay in memory for the next dictation. Native code: native/talktextasr (Rust, Apache 2.0).
 */
final class LocalAsr {
    static { System.loadLibrary("talktextasr"); }

    static native long load(String asrPath, String vadPath, int threads);
    static native void free(long models);
    static native long start(long models, String lang, String contextWords);
    static native String push(long session, float[] pcm, int n);
    static native String finish(long session);
    static native void close(long session);
    static native long lidLoad(String lidPath, String vadPath);
    static native String detect(long lid, float[] pcm, int n, String[] candidates);
    static native void lidFree(long lid);

    static final String VAD = "silero_vad.onnx", LID = "tinylid.bin", RO = "ro-sq.tzf", RU = "en-ru-uk.tzf";
    /** Bump when the model files in the APK change, so the unpacked copies are replaced. */
    private static final int VERSION = 1;

    private static long ro, ru, lid;

    static String file(String lang) { return "ru".equals(lang) ? RU : RO; }

    /** The unpacked model file; unpacks it from the APK the first time (a few seconds). */
    static synchronized File ensure(Context c, String name) throws IOException {
        File dir = new File(c.getFilesDir(), "asr" + VERSION);
        File f = new File(dir, name);
        if (f.isFile() && f.length() > 0) return f;
        dir.mkdirs();
        File[] old = c.getFilesDir().listFiles((d, n) -> n.startsWith("asr") && !n.equals("asr" + VERSION));
        if (old != null) for (File o : old) deleteAll(o);
        File tmp = new File(dir, name + ".part");
        try (InputStream in = new GZIPInputStream(c.getAssets().open("asr/" + name + ".gz"), 1 << 16);
             OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        if (!tmp.renameTo(f)) throw new IOException("rename " + name);
        return f;
    }

    private static void deleteAll(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteAll(k);
        f.delete();
    }

    private static int threads() { return Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)); }

    /** The recognizer for "ro" or "ru", loaded once. 0 if it cannot be loaded. */
    static synchronized long models(Context c, String lang) {
        boolean russian = "ru".equals(lang);
        long m = russian ? ru : ro;
        if (m != 0) return m;
        try {
            m = load(ensure(c, file(lang)).getPath(), ensure(c, VAD).getPath(), threads());
        } catch (IOException | RuntimeException e) {
            return 0;
        }
        if (russian) ru = m;
        else ro = m;
        return m;
    }

    /** The language detector, loaded once. 0 if it cannot be loaded. */
    static synchronized long lid(Context c) {
        if (lid != 0) return lid;
        try {
            lid = lidLoad(ensure(c, LID).getPath(), ensure(c, VAD).getPath());
        } catch (IOException | RuntimeException e) {
            lid = 0;
        }
        return lid;
    }

    /**
     * Unpacks everything and loads the language you used last and the detector, in the background. The other
     * language is loaded only when a dictation switches to it (about 120 MB of memory per loaded language).
     */
    static void warmUp(Context c, String first) {
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            models(app, first);
            lid(app);
            try { ensure(app, file("ru".equals(first) ? "ro" : "ru")); } catch (IOException ignored) { }
        }, "talktext-asr-load");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private LocalAsr() {}
}
