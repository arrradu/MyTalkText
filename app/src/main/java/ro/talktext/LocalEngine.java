package ro.talktext;

import android.content.Context;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * One live dictation on the phone. Starts in the language you dictated in last; tinylid listens to the first seconds
 * and, if you speak the other language (Romanian / Russian), the dictation switches to it and the audio heard so far
 * is recognized again, so nothing is lost. All work runs on one background thread, in the order the audio came.
 */
final class LocalEngine {
    interface Out { void live(String text); }

    static final float CHECK_FROM_S = 1.5f, CHECK_EVERY_S = 0.5f, DECIDE_BY_S = 6f;
    private static final String[] CANDIDATES = {"ro", "ru"};

    private final Context app;
    private final Out out;
    private final String context;
    private final ExecutorService thread = Executors.newSingleThreadExecutor(r -> new Thread(r, "talktext-asr"));
    private String lang;
    private long session;
    private float[] heard = new float[16000 * 8]; // the first seconds, kept until the language is decided
    private int heardN;
    private boolean decided;
    private float nextCheck = CHECK_FROM_S;
    private String shown = "";
    private volatile boolean failed;

    LocalEngine(Context c, String startLang, String context, Out out) {
        this.app = c.getApplicationContext();
        this.lang = "ru".equals(startLang) ? "ru" : "ro";
        this.context = context;
        this.out = out;
        thread.execute(this::open);
    }

    /** False when the models could not be loaded (then the dictation falls back to OpenAI). */
    boolean ok() { return !failed; }

    String language() { return lang; }

    private void open() {
        long m = LocalAsr.models(app, lang);
        session = m == 0 ? 0 : LocalAsr.start(m, lang, context);
        if (session == 0) failed = true;
    }

    /** Recorder thread: 16-bit samples. */
    void feed(short[] samples, int n) {
        float[] f = new float[n];
        for (int i = 0; i < n; i++) f[i] = samples[i] / 32768f;
        thread.execute(() -> accept(f));
    }

    private void accept(float[] pcm) {
        if (session == 0) return;
        if (!decided) {
            if (heardN + pcm.length > heard.length) heard = Arrays.copyOf(heard, Math.max(heard.length * 2, heardN + pcm.length));
            System.arraycopy(pcm, 0, heard, heardN, pcm.length);
            heardN += pcm.length;
        }
        show(LocalAsr.push(session, pcm, pcm.length));
        if (!decided && heardN / 16000f >= nextCheck) decide();
    }

    /** Is it Romanian or Russian? Russian is recognized surely and fast; Romanian is taken after 2 s of it. */
    private void decide() {
        float seconds = heardN / 16000f;
        nextCheck = seconds + CHECK_EVERY_S;
        long lid = LocalAsr.lid(app);
        String answer = lid == 0 ? null : LocalAsr.detect(lid, heard, heardN, CANDIDATES);
        String to = null;
        if (answer != null) {
            int colon = answer.indexOf(':');
            String l = answer.substring(0, colon);
            float p = Float.parseFloat(answer.substring(colon + 1));
            if ("ru".equals(l) && (p >= 0.5f || seconds >= 3f)) to = "ru";
            else if ("ro".equals(l) && seconds >= 2f) to = "ro";
        }
        if (to == null && seconds < DECIDE_BY_S) return;
        decided = true;
        if (to != null && !to.equals(lang)) switchTo(to);
        heard = null;
    }

    private void switchTo(String to) {
        long m = LocalAsr.models(app, to);
        long s = m == 0 ? 0 : LocalAsr.start(m, to, context);
        if (s == 0) return; // keep going in the first language
        LocalAsr.close(session);
        session = s;
        lang = to;
        Prefs.get(app).edit().putString("local_lang", to).apply();
        shown = "";
        show(LocalAsr.push(session, heard, heardN));
    }

    private void show(String text) {
        if (text == null || text.equals(shown)) return;
        shown = text;
        out.live(text);
    }

    /** Waits for the audio still queued, ends the dictation and returns its text ("" if nothing was heard). */
    String finish() {
        Future<String> f = thread.submit(() -> {
            if (session == 0) return "";
            String t = LocalAsr.finish(session);
            LocalAsr.close(session);
            session = 0;
            if (decided || heardN > 0) Prefs.get(app).edit().putString("local_lang", lang).apply();
            return t == null ? "" : t.trim();
        });
        try {
            return f.get();
        } catch (Exception e) {
            return shown;
        } finally {
            thread.shutdown();
        }
    }

    void cancel() {
        thread.execute(() -> {
            if (session != 0) LocalAsr.close(session);
            session = 0;
        });
        thread.shutdown();
    }

    static String lastLanguage(Context c) { return Prefs.get(c).getString("local_lang", "ro"); }
}
