package dev.hodegos;

import android.content.Context;
import android.content.SharedPreferences;
import dev.hodegos.proto.Dash;
import dev.hodegos.proto.DashAnswer;
import dev.hodegos.proto.FileTransfer;
import dev.hodegos.proto.Hex;
import dev.hodegos.proto.LinkGate;
import dev.hodegos.proto.Proto;
import dev.hodegos.proto.QueueRetry;
import dev.hodegos.theme.DesignStore;
import dev.hodegos.theme.Designs;
import dev.hodegos.theme.ThemePackage;
import dev.hodegos.theme.ThemeSpec;
import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Puts faces on the dash: a clock / speedometer / weather design or the gallery photo. One job at a time
 * on one worker thread, and only while it holds the link gate, so an upload never interleaves with
 * navigation or another transfer. Remembers what was applied per screen, what is selected in the app,
 * and what to send at the next connect.
 */
final class Faces {
    private Faces() {}

    /** Fourth "kind" next to ThemeSpec's three: the gallery photo. */
    static final String PHOTO = "photo";

    interface Callback {
        /** Any thread. percent 0..100, or -1 when unknown. */
        void progress(String text, int percent);
        /** Any thread. Exactly once. */
        void done(boolean ok, String text);
    }

    private static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "hodegos-faces");
        t.setDaemon(true);
        return t;
    });
    private static volatile boolean busy;
    private static final Pattern SENT = Pattern.compile("sent (\\d+)/(\\d+) files");

    static boolean isBusy() { return busy; }

    private static volatile DesignStore store;

    /** The one design store of the app: every screen and the upload worker share it, so its locking covers them all. */
    static DesignStore store(Context c) {
        DesignStore s = store;
        if (s == null) {
            synchronized (Faces.class) {
                if (store == null) store = new DesignStore(new File(c.getApplicationContext().getFilesDir(), "designs"));
                s = store;
            }
        }
        return s;
    }

    static String noun(String kind) {
        switch (kind) {
            case ThemeSpec.SPEEDOMETER: return "speedometer";
            case ThemeSpec.WEATHER: return "weather face";
            case PHOTO: return "photo";
            default: return "clock";
        }
    }

    static int location(String kind) {
        switch (kind) {
            case ThemeSpec.SPEEDOMETER: return Proto.LOC_SPEEDOMETER;
            case ThemeSpec.WEATHER: return Proto.LOC_WEATHER;
            case PHOTO: return Proto.LOC_GALLERY;
            default: return Proto.LOC_CLOCK;
        }
    }

    // ---------------------------------------------------------------- remembered state

    private static SharedPreferences p(Context c) { return Config.p(c); }

    private static ThemeSpec spec(Context c, String key) {
        String j = p(c).getString(key, null);
        if (j == null) return null;
        try { return ThemeSpec.fromJson(j); } catch (RuntimeException e) { return null; }
    }

    /** The design last sent to the dash for this screen, or null. */
    static ThemeSpec applied(Context c, String kind) { return spec(c, "face." + kind); }

    /** The same as stored text (cheap to compare), or null. */
    static String appliedJson(Context c, String kind) { return p(c).getString("face." + kind, null); }

    /** File name of the gallery photo last sent, or null. */
    static String appliedPhoto(Context c) { return p(c).getString("face." + PHOTO, null); }

    /** The design waiting for the next connect, or null. */
    static ThemeSpec pending(Context c, String kind) { return spec(c, "pending." + kind); }

    static String pendingPhoto(Context c) { return p(c).getString("pending." + PHOTO, null); }

    /** The queued design as stored text (cheap to compare), or null. */
    static String pendingJson(Context c, String kind) { return p(c).getString("pending." + kind, null); }

    static boolean hasPending(Context c, String kind) { return p(c).contains("pending." + kind); }

    /** The design shown in the app's Dash screens for this kind (what the user last looked at), or null. */
    static ThemeSpec selected(Context c, String kind) { return spec(c, "sel." + kind); }

    static void setSelected(Context c, ThemeSpec s) { p(c).edit().putString("sel." + s.kind, s.toJson()).apply(); }

    static String selectedPhoto(Context c) { return p(c).getString("sel." + PHOTO, null); }

    static void setSelectedPhoto(Context c, String name) { p(c).edit().putString("sel." + PHOTO, name).apply(); }

    /** Send this design when the dash next connects (or, when it is connected but busy, as soon as it is free). */
    static void queue(Context c, ThemeSpec s) { p(c).edit().putString("pending." + s.kind, s.toJson()).remove("pending_error." + s.kind).apply(); }

    /** The dash's unit became known or changed: a built-in speedometer that waits to be sent, or is shown in the app, gets it. */
    static void adoptUnit(Context c) {
        for (String key : new String[]{"pending." + ThemeSpec.SPEEDOMETER, "sel." + ThemeSpec.SPEEDOMETER}) {
            ThemeSpec s = spec(c, key);
            if (Designs.adoptUnit(s)) p(c).edit().putString(key, s.toJson()).apply();
        }
    }

    /**
     * What is under the photo on one of the user's own designs, for "Remove photo". Kept here and not in the
     * design, which may be shared.
     */
    static void keepBackground(Context c, String id, String mode) { p(c).edit().putString("under." + id, mode).apply(); }

    static void forgetBackground(Context c, String id) { p(c).edit().remove("under." + id).apply(); }

    static String backgroundUnder(Context c, ThemeSpec s) { return Designs.backgroundUnder(s, p(c).getString("under." + s.id, ThemeSpec.BG_SOLID)); }

    static void queuePhoto(Context c, String name) {
        if (name == null) return;
        p(c).edit().putString("pending." + PHOTO, name).remove("pending_error." + PHOTO).apply();
    }

    static void cancelPending(Context c, String kind) { p(c).edit().remove("pending." + kind).remove("pending_error." + kind).apply(); }

    /** Why the queued face of this kind was given up ("" = no such thing): shown until the user sends or queues again. */
    static String pendingError(Context c, String kind) { return p(c).getString("pending_error." + kind, ""); }

    /** Keep why a send (or a removal) failed when the screen that asked for it is gone: Home and Dash screens show it. */
    static void keepError(Context c, String kind, String text) {
        p(c).edit().putString("pending_error." + kind, text).apply();
        DashService.notifyFaces();
    }

    static void clearPendingError(Context c, String kind) { if (p(c).contains("pending_error." + kind)) p(c).edit().remove("pending_error." + kind).apply(); }

    /** Photos that must not be deleted: those of selected, applied and pending faces. */
    static Set<String> photosInUse(Context c) {
        Set<String> keep = new HashSet<>();
        for (String k : ThemeSpec.KINDS) {
            for (ThemeSpec s : new ThemeSpec[]{applied(c, k), pending(c, k), selected(c, k)}) if (s != null && !s.photo.isEmpty()) keep.add(s.photo);
        }
        for (String n : new String[]{appliedPhoto(c), pendingPhoto(c), selectedPhoto(c)}) if (n != null) keep.add(n);
        return keep;
    }

    // ---------------------------------------------------------------- words for results

    private static String notConnected() { return "Not connected to your dash."; }

    // ---------------------------------------------------------------- jobs

    private interface Job { String run(Dash d, Callback cb) throws Exception; }

    /** The dash (or the design itself) said no. permanent = trying the same thing again cannot help. */
    private static final class Refused extends Exception {
        final boolean permanent;
        Refused(String m, boolean permanent) { super(m); this.permanent = permanent; }
    }

    /**
     * Run a job on the worker with the gate held. The job returns the success text or throws.
     * cb.done is called exactly once, after busy is cleared and the gate released (so a listener that looks
     * at the state, or sends the next thing, sees the link free). queuedKind != null: this is the queued
     * face of that kind (tried[0] = the entry the job read); when it fails for good the queue entry is dropped
     * and the reason kept for the screens.
     */
    private static void submit(Context ctx, Callback cb, String queuedKind, String[] tried, Job job) {
        worker.execute(() -> {
            boolean ok = false, permanent = false, claimed = false;
            String text = "";
            try {
                DashService svc = DashService.get();
                Dash d = svc == null || !svc.isConnected() ? null : svc.dash();
                if (d == null) text = notConnected();
                else if (!(claimed = DashService.GATE.claim(LinkGate.FACES))) text = LinkGate.busyText(DashService.GATE.owner());
                else {
                    busy = true;
                    text = job.run(d, cb);
                    ok = true;
                }
            } catch (Refused e) {
                text = e.getMessage();
                permanent = e.permanent;
            } catch (IOException e) {
                DashService.logLine("face upload failed: " + e.getMessage());
                text = "The connection dropped. Try again.";
            } catch (Throwable e) {
                DashService.logLine("face upload failed: " + e);
                text = "Could not prepare this design: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()) + ".";
                permanent = true;
            } finally {
                busy = false;
                if (claimed) DashService.GATE.release(LinkGate.FACES);
            }
            try {
                // (not an entry the user queued while this one was on its way: that one was never tried)
                if (!ok && permanent && queuedKind != null && tried != null && tried[0] != null
                        && tried[0].equals(p(ctx).getString("pending." + queuedKind, null))) {
                    p(ctx).edit().remove("pending." + queuedKind).putString("pending_error." + queuedKind, "Not sent: " + text).apply();
                    DashService.logLine("queued " + noun(queuedKind) + " dropped: " + text);
                }
            } catch (Throwable ignored) {
            }
            try { cb.done(ok, text); }
            catch (Throwable t) { DashService.logLine("face callback: " + t); }
            DashService.notifyFaces();      // no longer busy: Home and Dash screens say so
        });
    }

    private static FileTransfer.Progress progress(Callback cb, String text) {
        return msg -> {
            Matcher m = SENT.matcher(msg);
            if (m.find()) {
                int n = Integer.parseInt(m.group(1)), of = Math.max(1, Integer.parseInt(m.group(2)));
                cb.progress(text, 10 + 85 * n / of);
            }
        };
    }

    /**
     * Upload; when the dash says EXIST although Hodegos last put something else there, clear the screen and
     * send again. Once the screen is cleared the dash no longer has what Hodegos remembered for it, so that
     * memory (face.&lt;kind&gt;) is cleared too, whatever happens to the second upload.
     */
    private static FileTransfer.Result upload(Context ctx, String kind, Dash d, int location, byte[] contentId, List<FileTransfer.XFile> files,
                                              boolean sameAsApplied, Callback cb, String text) throws IOException, Refused {
        try {
            return uploadOrRefused(ctx, kind, d, location, contentId, files, sameAsApplied, cb, text);
        } catch (FileTransfer.Refused e) {      // the link is fine: the dash took the task and then not a file of it
            DashService.logLine("face upload 0x" + Integer.toHexString(location) + ": " + e.getMessage());
            String st = Proto.statusName(e.status);
            throw new Refused(DashAnswer.words(st, noun(kind)), !DashAnswer.passing(st));
        }
    }

    private static FileTransfer.Result uploadOrRefused(Context ctx, String kind, Dash d, int location, byte[] contentId, List<FileTransfer.XFile> files,
                                                       boolean sameAsApplied, Callback cb, String text) throws IOException, Refused {
        FileTransfer ft = new FileTransfer(d);
        FileTransfer.Result r = ft.uploadPackage(location, contentId, files, progress(cb, text));
        if ("EXIST".equals(r.status) && !sameAsApplied) {
            DashService.logLine("dash has this contentId but another face was applied last: remove, then send again");
            String st = ft.remove(location);
            // DEVICE = nothing was stored there
            if (!"OK".equals(st) && !"DEVICE".equals(st)) {
                DashService.logLine("face remove before re-send: " + st);
                throw new Refused(DashAnswer.words(st, noun(kind)) + " Send it again.", !DashAnswer.passing(st));
            }
            p(ctx).edit().remove("face." + kind).remove("face." + kind + ".cid").apply();
            r = ft.uploadPackage(location, contentId, files, progress(cb, text));
        }
        DashService.logLine("face upload 0x" + Integer.toHexString(location) + ": " + r);
        return r;
    }

    /** before = what waited in the queue when the user tapped Send (null: nothing, or this is the queue's own turn). */
    private static Job designJob(Context ctx, ThemeSpec design, String before) {
        ThemeSpec s = design.copy().normalize();
        String what = noun(s.kind);
        return (d, c) -> {
            c.progress("Drawing your " + what + "\u2026", 3);
            // a design with a photo whose file is gone would go out with a plain background: say so instead
            if (s.hasPhoto() && store(ctx).readPhoto(s.photo) == null) throw new Refused("The photo is no longer on this phone. Choose it again.", true);
            ThemePackage pkg = ThemePackage.build(s, new ThemeRenderer(store(ctx)));
            String problem = pkg.problem();
            if (problem != null) throw new Refused("Could not prepare this design: " + problem + ".", true);
            String was = p(ctx).getString("face." + s.kind + ".cid", "");
            c.progress("Sending to the dash\u2026", 10);
            FileTransfer.Result r = upload(ctx, s.kind, d, pkg.location, pkg.contentId, pkg.files, was.equals(pkg.contentIdHex()), c, "Sending to the dash\u2026");
            if (!r.ok()) throw new Refused(DashAnswer.words(r.status, what), !DashAnswer.passing(r.status));
            SharedPreferences.Editor ed = p(ctx).edit().putString("face." + s.kind, s.toJson()).putString("face." + s.kind + ".cid", pkg.contentIdHex())
                    .remove("pending_error." + s.kind);
            if (QueueRetry.settled(waiting(ctx, s.kind), s.toJson(), before)) ed.remove("pending." + s.kind);
            ed.apply();
            String extra = "";
            if (ThemeSpec.WEATHER.equals(s.kind)) {
                if (WeatherFeed.enabled(ctx)) WeatherFeed.refresh(ctx, false);
                else extra = " Weather is off: switch it on in Settings.";
            }
            if ("EXIST".equals(r.status)) return "The dash already has this " + what + "." + extra;
            return "Done. The dash has your new " + what + "." + extra;
        };
    }

    /** The queued design as designs are written now, or null: comparable whatever version of the app stored it. */
    private static String waiting(Context c, String kind) {
        ThemeSpec q = pending(c, kind);
        return q == null ? null : q.toJson();
    }

    private static Job photoJob(Context ctx, String name, String before) {
        return (d, c) -> {
            byte[] jpg = name == null ? null : store(ctx).readPhoto(name);
            if (jpg == null) throw new Refused("The photo is no longer on this phone. Choose it again.", true);
            FileTransfer.XFile x = FileTransfer.XFile.photo(jpg, 0);       // the first of the dash's six photo slots
            byte[] cid = FileTransfer.galleryId(List.of(x));
            c.progress("Sending to the dash\u2026", 10);
            FileTransfer.Result r = upload(ctx, PHOTO, d, Proto.LOC_GALLERY, cid, List.of(x), Hex.of(cid).equals(p(ctx).getString("face." + PHOTO + ".cid", "")), c, "Sending to the dash\u2026");
            if (!r.ok()) throw new Refused(DashAnswer.words(r.status, "photo"), !DashAnswer.passing(r.status));
            SharedPreferences.Editor ed = p(ctx).edit().putString("face." + PHOTO, name).putString("face." + PHOTO + ".cid", Hex.of(cid))
                    .remove("pending_error." + PHOTO);
            if (QueueRetry.settled(pendingPhoto(ctx), name, before)) ed.remove("pending." + PHOTO);
            ed.apply();
            if ("EXIST".equals(r.status)) return "The dash already has this photo.";
            return "Done. The dash has your photo.";
        };
    }

    /** Send a design to the dash now. */
    static void send(Context context, ThemeSpec design, Callback cb) {
        Context ctx = context.getApplicationContext();
        submit(ctx, cb, null, null, designJob(ctx, design, waiting(ctx, design.kind)));
    }

    /** Send a 480x480 JPEG (a file of the design store's photo folder) as the gallery photo. */
    static void sendPhoto(Context context, String name, Callback cb) {
        Context ctx = context.getApplicationContext();
        submit(ctx, cb, null, null, photoJob(ctx, name, pendingPhoto(ctx)));
    }

    /** Clear a screen on the dash (it falls back to its own face). */
    static void remove(Context context, String kind, Callback cb) {
        Context ctx = context.getApplicationContext();
        submit(ctx, cb, null, null, (d, c) -> {
            c.progress("Asking the dash\u2026", -1);
            String st = new FileTransfer(d).remove(location(kind));
            DashService.logLine("face remove " + kind + ": " + st);
            // DEVICE = nothing was stored there
            if (!"OK".equals(st) && !"DEVICE".equals(st)) throw new Refused(DashAnswer.words(st, noun(kind)), !DashAnswer.passing(st));
            p(ctx).edit().remove("face." + kind).remove("face." + kind + ".cid").remove("pending." + kind).remove("pending_error." + kind).apply();
            return "DEVICE".equals(st) ? "The dash had no custom " + noun(kind) + "." : "Removed. The dash shows its own " + noun(kind) + " again.";
        });
    }

    private static final QueueRetry RETRY = new QueueRetry();

    /** Kinds whose queued send is waiting on the worker or running: a second trigger must not send them twice. */
    private static final Set<String> queuedInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Send whatever is queued, in order. Called when the dash connects and each time the link becomes free
     * again (navigation ended, another transfer finished): a queued face that found the link busy gets its
     * next chance then. What is queued is read when its turn comes, so cancelling or re-queueing in between
     * is honoured. Cheap and safe from any thread.
     */
    static void sendPending(Context context) {
        Context ctx = context.getApplicationContext();
        for (String k : new String[]{ThemeSpec.CLOCK, ThemeSpec.SPEEDOMETER, ThemeSpec.WEATHER, PHOTO}) {
            if (!hasPending(ctx, k) || !queuedInFlight.add(k)) continue;
            final String[] tried = {null};      // the queue entry this run read
            Callback log = new Callback() {
                @Override public void progress(String text, int percent) {}
                @Override public void done(boolean ok, String text) {
                    queuedInFlight.remove(k);
                    DashService.logLine("queued " + noun(k) + ": " + text);
                    // A trigger that came while this run was in flight was skipped (see queuedInFlight). If the
                    // user queued something else meanwhile, it is still waiting and nothing would send it until
                    // the next connect: go again now. An entry the dash cannot take just now (busy, the scooter
                    // moving) goes again later, at a growing distance (QueueRetry). Both only with the link up and free.
                    try {
                        DashService svc = DashService.get();
                        boolean free = svc != null && svc.isConnected() && DashService.GATE.owner() == null;
                        long wait = RETRY.afterRun(ok, tried[0], p(ctx).getString("pending." + k, null), free);
                        if (wait == 0) sendPending(ctx);
                        else if (wait > 0) worker.schedule(() -> { RETRY.fired(); DashService.linkFree(); }, wait, TimeUnit.MILLISECONDS);
                    } catch (RuntimeException e) {
                        DashService.logLine("queued " + noun(k) + ": " + e);
                    }
                }
            };
            submit(ctx, log, k, tried, (d, c) -> {
                tried[0] = p(ctx).getString("pending." + k, null);
                if (tried[0] == null) return "no longer queued";
                if (PHOTO.equals(k)) return photoJob(ctx, tried[0], null).run(d, c);
                ThemeSpec s;
                try { s = ThemeSpec.fromJson(tried[0]); } catch (RuntimeException e) { s = null; }
                if (s == null) throw new Refused("The queued design could not be read.", true);
                return designJob(ctx, s, null).run(d, c);
            });
        }
    }
}
