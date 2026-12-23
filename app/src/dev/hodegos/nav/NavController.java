package dev.hodegos.nav;

import dev.hodegos.proto.Dash;
import dev.hodegos.proto.FileTransfer;
import dev.hodegos.proto.Hex;
import dev.hodegos.proto.Mono;
import dev.hodegos.proto.Proto;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Turns {@link NavState}s into the dash's navigation screen.
 *
 * On the first active state it opens a navigation task the way the dash expects (FILE_OFFER type DATA,
 * location NAVIGATION, BEGIN; FileTransfer keeps it alive with CONTINUE), uploads the images the state
 * needs by fileId, then sends NAV_UPDATE. An update waits only for the arrow and the road names (and for the first
 * overview image of a task); a new overview image and the two map pictures, which are large, are uploaded after
 * it, one at a time with a newer state going out in between, and the next update shows them. Until then the
 * dash keeps the ones it has, where they still fit the route. Images are deduplicated by content: an unchanged arrow or
 * road name is not uploaded again. FileIds come from {@link #FIRST_FILE_ID} to {@link #LAST_FILE_ID}, each
 * used once per task and never overwritten (the dash answers EXIST for an id it already holds). When all are
 * used, the task is finished with DONE and a new one opened in the same breath, as after a link drop: a fresh
 * id space, and the images the dash is showing go out again under new ids. A navigation fileId the dash
 * answers EXIST for was not uploaded: the image is sent again under an id not used in this task.
 * Opening a new task for fresh ids rests on the dash forgetting a task's files at DONE. Should it not (the
 * first uploads of the new task are all answered EXIST), or should the ids run out again within
 * {@link #renewMinMs}, no further task is opened on this link and no new image is sent: updates go on with the
 * images the dash has and the distance, instead of DONE/BEGIN and a dozen uploads a second for ever.
 * A failed update counts for the rate limit like a sent one.
 * At most one update per {@link #minIntervalMs}, always the latest state. An inactive state finishes the
 * task with DONE. If the link drops, the task is reopened and the images re-sent when a dash is back.
 *
 * Plain Java: the JVM self-test drives it against FakeDash. One worker thread does all link traffic.
 */
public final class NavController {
    /** Image maker (android.graphics on the phone, a stub in the self-test). Any method may return null = no image. */
    public interface Renderer {
        /** Next-turn image, 265x265 PNG. */
        byte[] turnImage(NavState s);
        /** Road-name image, a PNG of this size (current road {@link #CUR_ROAD_W}x{@link #CUR_ROAD_H}, next road {@link #NEXT_ROAD_W}x{@link #NEXT_ROAD_H}). */
        byte[] roadImage(String text, int width, int height);
        /** Overall status image (ETA, time, distance, battery), 480x480 JPEG. */
        byte[] overallImage(NavState s);
        /** The route in this view, a 480x480 JPEG, for the dash's overview page (whole) or its near view page (near). */
        default byte[] mapImage(MapView v, boolean whole) { return null; }
    }

    public interface Host {
        /** The connected dash once its opening exchange is done, else null. */
        Dash dash();
        void log(String msg);
        /** The state or the task changed (for the phone UI). Any thread. */
        void onNavChanged();
        /** Claim the link for a navigation task (one transfer task at a time, see LinkGate). False = busy, tried again later. */
        default boolean claimLink() { return true; }
        /** The navigation task is closed or gone. */
        default void releaseLink() {}
        /**
         * Give the link back. taskWasOpen = a task that was open on the dash has ended (others waiting for the
         * link get their turn); false = BEGIN failed, nothing was ever open.
         */
        default void releaseLink(boolean taskWasOpen) { releaseLink(); }
    }

    /**
     * FileIds of a navigation task. The dash accepts ids from 1 up, each used once within a task; Hodegos starts at 51 and goes on to 250, then opens a new task.
     */
    public static final int FIRST_FILE_ID = 51, LAST_FILE_ID = 250;
    /** Road-name image sizes the dash shows whole: the current road's is smaller than the next road's. */
    public static final int CUR_ROAD_W = 251, CUR_ROAD_H = 77, NEXT_ROAD_W = 265, NEXT_ROAD_H = 92;
    /** An image the dash answers EXIST for is sent again under a new id at most this many times per update. */
    private static final int EXIST_ROUNDS = 3;
    /** The last fileId handed out before a new task is opened for a fresh id space (the self-test lowers it). */
    public volatile int lastFileId = LAST_FILE_ID;
    /** Turn icon code sent with every update (24: the image carries the real arrow). */
    public static final int ICON = 24;

    public volatile long minIntervalMs = 1000, retryMs = 2000, overallMinIntervalMs = 60_000, keepAliveMs = 10_000;
    /** Two renewals of the task closer together than this: something is wrong, no more of them on this link. */
    public volatile long renewMinMs = 5 * 60_000L;
    /** Waits between tries to open the navigation task after the dash refused or did not answer BEGIN; the last one repeats. */
    public static final long[] BEGIN_RETRY_MS = {2000, 5000, 15_000, 30_000};
    private final dev.hodegos.proto.Backoff beginBackoff = new dev.hodegos.proto.Backoff(BEGIN_RETRY_MS);
    /** Worker thread only: no BEGIN before this time. */
    private long beginNotBefore;
    /** Worker thread only: the link that refused; another link is tried at once. */
    private Dash beginDash;

    private final Host host;
    private final Renderer renderer;
    private final Object lock = new Object();
    private NavState latest = NavState.IDLE;        // guarded by lock
    private boolean dirty, stopped;                 // guarded by lock
    /** The states from here on belong to another navigation than the last one shown. */
    private boolean newTrip;                        // guarded by lock
    /** The next state given to update() is the first of another navigation; until it comes, latest is the old one's. */
    private boolean nextIsNew;                      // guarded by lock
    private final Thread worker;

    // worker thread only
    private FileTransfer.Task task;
    private Dash taskDash;
    private NavState sent;
    private long lastSentAt;
    /** content MD5 -> fileId, least recently used first. */
    private final LinkedHashMap<String, Integer> ids = new LinkedHashMap<>(64, 0.75f, true);
    private final ArrayDeque<Integer> freeIds = new ArrayDeque<>();
    private int nextId = FIRST_FILE_ID;
    /** Set by idFor when no id is left for a new image; show() then opens a new task. */
    private boolean exhausted, outOfIds;
    private final Map<String, byte[]> roadMemo = new HashMap<>();
    private boolean waitingForLink;
    /** When the task was last renewed (0: never), and whether its first uploads are still to come. */
    private long renewedAt;
    private boolean firstAfterRenew;
    /** The link on which no new image is sent and no task renewed any more (see the class comment); null: none. */
    private Dash imagesOffDash;
    private String turnKey, overallKey;
    private byte[] turnBytes, overallBytes;
    private long overallAt;
    /** The overview in hand shows an arrival time or a time left. */
    private boolean overallTimed;
    // the two map pages: the whole route (drawn once a route) and the route around the rider (drawn again as the rider nears its edge)
    private MapView fitView, nearView;
    private byte[] fitBytes, nearBytes;
    private long nearAt;
    /** The near view: metres a pixel, how far ahead of the rider its middle is, how near its edge a new one is drawn, and how often at most. */
    public volatile double nearMetersPerPixel = 3, nearAheadPx = 150, nearEdgePx = 170;
    public volatile long nearMinIntervalMs = 20_000;
    // what the dash has of the pictures that are uploaded after an update: the overview's fileId, the near view and its fileId (0: none in this task)
    private int overallOnDash, nearOnDash;
    private MapView nearViewOnDash;
    /** One of those pictures is still to be uploaded, or was and is not in an update yet. */
    private boolean picturesDue;
    /** Traffic keeps left, as the last state that knew it said. */
    private boolean leftHand;

    // for the UI and the self-test
    public volatile int updatesSent, imagesUploaded, tasksOpened, tasksRenewed, tasksLost;
    /** The dash refused this many file starts in a row: it no longer has our task (it forgets one that sat idle). */
    static final int REFUSALS_LOST = 2;
    private int refusals, lostInARow;
    private volatile boolean taskOpen;
    private volatile boolean newImagesOff;

    /** True once this link gets no new images any more (the dash kept answering EXIST after a new task, or ids ran out twice in a row). */
    public boolean newImagesOff() { return newImagesOff; }

    /**
     * Wake the worker without giving it a state: the link has come (back) up and what is current should show
     * now. Unlike update(current()) this can never put an older state back after a newer one or after the end.
     */
    public void poke() {
        synchronized (lock) {
            if (stopped) return;
            dirty = true;
            lock.notifyAll();
        }
    }

    public NavController(Host host, Renderer renderer) {
        this.host = host;
        this.renderer = renderer;
        worker = new Thread(this::run, "hodegos-nav");
        worker.setDaemon(true);
        worker.start();
    }

    /** New state from the source (any thread). null or inactive = navigation ended. */
    public void update(NavState s) {
        if (s == null || !s.active) s = NavState.IDLE;
        synchronized (lock) {
            if (stopped) return;
            latest = s;
            if (!s.active || nextIsNew) newTrip = true;     // the worker may never see an end: the next state can replace it first
            nextIsNew = false;
            dirty = true;
            lock.notifyAll();
        }
        host.onNavChanged();
    }

    /** The source goes on with another navigation without an end in between (any thread; before its first state). */
    public void newTrip() { synchronized (lock) { nextIsNew = true; } }

    public void stop() { update(NavState.IDLE); }

    /** The latest state given to update(). */
    public NavState current() { synchronized (lock) { return latest; } }

    /** True while a navigation task is open on the dash. */
    public boolean isTaskOpen() { return taskOpen; }

    /** End navigation (DONE if a task is open) and stop the worker. Waits up to waitMs. */
    public void shutdown(long waitMs) {
        synchronized (lock) {
            stopped = true;
            latest = NavState.IDLE;
            lock.notifyAll();
        }
        try { worker.join(waitMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ---------------------------------------------------------------- worker

    private void run() {
        while (true) {
            NavState want;
            boolean last, fresh;
            try {
                synchronized (lock) {
                    if (!stopped && !dirty) {
                        // nothing new: while navigating wake up now and then to notice a dropped or returned link
                        if (latest.active) lock.wait(retryMs); else lock.wait();
                    }
                    // rate limit: never two updates within minIntervalMs; whatever is latest afterwards goes out
                    while (!stopped && latest.active) {
                        long w = lastSentAt + minIntervalMs - Mono.ms();
                        if (w <= 0) break;
                        lock.wait(w);
                    }
                    want = latest;
                    dirty = false;
                    fresh = newTrip;
                    newTrip = false;
                    last = stopped;
                }
            } catch (InterruptedException e) {
                return;
            }
            try {
                if (fresh) forgetTrip();
                if (want.active) show(want); else end();
            } catch (IOException | RuntimeException e) {
                host.log("navigation: " + (e.getMessage() != null ? e.getMessage() : e.toString()));
                lastSentAt = Mono.ms();        // the next try keeps the minimum interval too
            }
            if (last) return;
        }
    }

    /** The last trip's overview must not show on this one, also where its end was never seen: the next update waits for a new one. */
    private void forgetTrip() {
        overallBytes = null;
        overallKey = null;
        overallAt = 0;
        overallOnDash = 0;
        picturesDue = true;         // also when the state was sent already, in the middle of the change
    }

    private void end() {
        beginBackoff.reset();           // the next route starts with a fresh schedule
        beginNotBefore = 0;
        // the next navigation starts with pictures of its own: never the last trip's arrow (its overview: forgetTrip)
        forgetTrip();
        turnBytes = null;
        turnKey = null;
        fitView = nearView = null;
        fitBytes = nearBytes = null;
        nearAt = 0;
        roadMemo.clear();
        if (task == null) return;
        FileTransfer.Task t = task;
        forgetTask();
        try {
            if (t.isOpen()) host.log("navigation ended: " + t.finish(Proto.OFFER_DONE));
            else t.close();
        } catch (IOException e) {
            host.log("navigation end: " + e.getMessage());
        } finally {
            host.releaseLink(true);       // only once the task is closed on the dash
        }
    }

    private void forgetTask() {
        task = null;
        taskDash = null;
        sent = null;
        ids.clear();
        freeIds.clear();
        nextId = FIRST_FILE_ID;
        exhausted = outOfIds = false;
        firstAfterRenew = false;
        nothingOnDash();
        setTaskOpen(false);
    }

    /** The task's pictures are gone with it. */
    private void nothingOnDash() {
        overallOnDash = nearOnDash = 0;
        nearViewOnDash = null;
        picturesDue = false;
    }

    /**
     * Did the new task bring no fresh id space? Only when every one of its first uploads was answered EXIST.
     * EXIST for some of them is the ordinary case of an id the dash holds: that image goes out under another id.
     */
    public static boolean allExist(boolean firstAfterRenew, int uploads, int existed) {
        return firstAfterRenew && uploads > 0 && existed >= uploads;
    }

    /** No new images and no new task on this link from here on. Said once. */
    private void imagesOff(Dash d, String why) {
        if (imagesOffDash == d) return;
        imagesOffDash = d;
        newImagesOff = true;
        host.log("navigation: " + why + "; no new images on this link, updates go on without them");
    }

    /**
     * Every fileId of this task is used: finish it with DONE and open a new one at once, keeping the link (the
     * gate stays ours). False when the new task did not open; the next update tries again, as after a link drop.
     */
    private boolean renewTask(Dash d) throws IOException {
        host.log("navigation: all fileIds " + FIRST_FILE_ID + ".." + lastFileId + " are used in this task; opening a new one");
        FileTransfer.Task t = task;
        task = null;
        taskDash = null;
        sent = null;
        ids.clear();
        freeIds.clear();
        nextId = FIRST_FILE_ID;
        exhausted = outOfIds = false;
        nothingOnDash();
        try {
            if (t.isOpen()) t.finish(Proto.OFFER_DONE); else t.close();
        } catch (IOException | RuntimeException e) {
            setTaskOpen(false);
            host.releaseLink(true);
            throw e;
        }
        FileTransfer ft = new FileTransfer(d);
        ft.keepAliveMs = keepAliveMs;
        FileTransfer.Task n;
        try { n = ft.begin(Proto.TYPE_DATA, Proto.LOC_NAVIGATION, 0, null); }
        catch (IOException | RuntimeException e) { setTaskOpen(false); renewFailed(d); throw e; }
        if (!n.isOpen()) {
            setTaskOpen(false);
            long wait = renewFailed(d);
            host.log("navigation task not opened: " + n.beginStatus + ", next try in " + wait / 1000 + " s");
            return false;
        }
        task = n;
        taskDash = d;
        tasksOpened++;
        tasksRenewed++;
        host.log("navigation task " + n.id + " open");
        return true;
    }

    /** As beginFailed, but a task was open until a moment ago: whoever waits for the link gets a turn. */
    private long renewFailed(Dash d) {
        beginDash = d;
        long wait = beginBackoff.next();
        beginNotBefore = Mono.ms() + wait;
        host.releaseLink(true);
        return wait;
    }

    /**
     * The dash refuses the files of our task: it has forgotten the task. Drop it here too; the retry that follows
     * opens a new one and sends the images again, as after a link drop. A second loss with no upload in between
     * waits like a refused BEGIN, so a dash that refuses everything is not asked every other second.
     */
    private void taskLost(Dash d, FileTransfer.Refused e) {
        FileTransfer.Task t = task;
        host.log("navigation: the dash refuses files for task " + t.id + " (" + Proto.statusName(e.status) + "): opening a new task");
        forgetTask();
        try { if (t.isOpen()) t.finish(Proto.OFFER_DONE); else t.close(); } catch (IOException | RuntimeException x) { t.close(); }
        host.releaseLink(true);
        refusals = 0;
        tasksLost++;
        if (lostInARow++ == 0) { beginBackoff.reset(); beginNotBefore = 0; }
        else { beginDash = d; beginNotBefore = Mono.ms() + beginBackoff.next(); }
    }

    private void setTaskOpen(boolean open) {
        if (taskOpen == open) return;
        taskOpen = open;
        host.onNavChanged();
    }

    private void show(NavState s) throws IOException {
        Dash d = host.dash();
        if (d == null || !d.link.isRunning()) {
            if (task != null) {
                host.log("navigation: link lost, will resume when the dash is back");
                FileTransfer.Task t = task;
                forgetTask();
                t.close();
                host.releaseLink(true);
            }
            beginBackoff.reset();       // a new link: try at once
            beginNotBefore = 0;
            return;
        }
        if (task == null || taskDash != d || !task.isOpen()) {
            if (task != null) {
                FileTransfer.Task t = task;
                forgetTask();
                t.close();
                host.releaseLink(true);
                beginBackoff.reset();
                beginNotBefore = 0;
            }
            // the dash refused BEGIN (or did not answer) a moment ago: not again at every update and wake-up
            if (d == beginDash && Mono.ms() < beginNotBefore) return;
            if (!host.claimLink()) {    // a face upload has the link: tried again at the next wake-up
                if (!waitingForLink) host.log("navigation: waiting, another transfer is using the dash");
                waitingForLink = true;
                return;
            }
            waitingForLink = false;
            FileTransfer ft = new FileTransfer(d);
            ft.keepAliveMs = keepAliveMs;
            FileTransfer.Task t;
            try { t = ft.begin(Proto.TYPE_DATA, Proto.LOC_NAVIGATION, 0, null); }
            catch (IOException | RuntimeException e) { beginFailed(d); throw e; }
            if (!t.isOpen()) {
                long wait = beginFailed(d);
                host.log("navigation task not opened: " + t.beginStatus + ", next try in " + wait / 1000 + " s");
                return;
            }
            beginBackoff.reset();
            beginNotBefore = 0;
            task = t;
            taskDash = d;
            tasksOpened++;
            setTaskOpen(true);
            host.log("navigation task " + t.id + " open");
        }
        if (s == sent && !picturesDue) return;          // woke up only to check the link

        byte[] turnPng = turnImage(s), curPng = roadImage(s.currentRoad, CUR_ROAD_W, CUR_ROAD_H),
                nextPng = roadImage(s.nextRoad, NEXT_ROAD_W, NEXT_ROAD_H), overallJpg = overallImage(s);
        mapViews(s);
        int[] got;
        boolean renewed = false;
        while (true) {
            got = place(d, renewed, turnPng, curPng, nextPng, overallOnDash == 0 ? overallJpg : null);
            if (got != null) break;
            // no id left for a new image: a new task (nothing of this round was uploaded), then all of them again
            renewed = true;
            if (!renewTask(d)) return;
            firstAfterRenew = true;
        }
        if (overallOnDash == 0) overallOnDash = got[3];
        s = newest(s);
        if (s == null) return;                  // ended during the upload

        // the pictures that are not worth waiting for: what the dash has now, and what is still to be sent
        List<byte[]> due = new ArrayList<>();
        int overall = 0, fit = 0, near = 0;
        if (overallJpg != null) {
            if (isNew(overallJpg)) due.add(overallJpg); else overallOnDash = onDash(overallJpg);
            overall = overallOnDash;
        }
        if (marked(fitView, s)) {
            if (isNew(fitBytes)) due.add(fitBytes); else fit = onDash(fitBytes);
        }
        if (marked(nearView, s)) {
            if (isNew(nearBytes)) due.add(nearBytes); else { nearOnDash = onDash(nearBytes); nearViewOnDash = nearView; }
        }
        // the near view from before, while the new one is on its way: still right on the same route
        if (nearViewOnDash != null && nearViewOnDash.lat == s.routeLat && marked(nearViewOnDash, s)) near = nearOnDash;

        Proto.Nav n = new Proto.Nav();          // everything else 0, iconAfter 0xFF, as the dash expects
        n.dist = Math.max(0, s.distanceToTurnMeters);
        n.blocks = 0xFFFF;
        n.icon = ICON;
        n.nextTurnFile = got[0];
        n.curRoadFile = got[1];
        n.nextRoadFile = got[2];
        n.overallFile = overall;
        if (fit != 0) { n.overviewFile = fit; n.bfX = (int) Math.round(fitView.x(s.posLat, s.posLon)); n.bfY = (int) Math.round(fitView.y(s.posLat, s.posLon)); }
        if (near != 0) { n.nearViewFile = near; n.v2dX = (int) Math.round(nearViewOnDash.x(s.posLat, s.posLon)); n.v2dY = (int) Math.round(nearViewOnDash.y(s.posLat, s.posLon)); }
        if (!Double.isNaN(s.heading)) n.angle = (int) Math.round(s.heading) % 360;
        // 1 = right-hand traffic (steering wheel on the left), 0 = left-hand traffic
        if (s.leftHand != null) leftHand = s.leftHand;
        n.leftDrive = leftHand ? 0 : 1;
        d.send(Proto.navigation(n));            // a notify: link ack only, no command reply
        lastSentAt = Mono.ms();
        sent = s;
        updatesSent++;

        picturesDue = !due.isEmpty();
        for (int i = 0; i < due.size(); i++) {
            if (i > 0 && newerWaiting()) return;        // it goes out first, then the rest
            if (place(d, false, due.get(i)) == null) {  // no id left: a new task, and the next update sends everything again
                if (renewTask(d)) firstAfterRenew = true;
                break;
            }
        }
        if (!due.isEmpty()) poke();             // show them as soon as the minimum interval allows
    }

    /**
     * The state to send once the images for s are on the dash: the newest one when it needs the same images (an
     * upload takes seconds, and the distance goes on), else s itself, and the newest one follows as an update of its
     * own. null: the navigation has ended (another one may have begun).
     */
    private NavState newest(NavState s) {
        NavState n;
        synchronized (lock) { n = latest; if (newTrip || !n.active) return null; }
        return n != s && turnKey(n).equals(turnKey(s)) && Objects.equals(n.currentRoad, s.currentRoad) && Objects.equals(n.nextRoad, s.nextRoad)
                && n.routeLat == s.routeLat && (hasTrip(s) || !hasTrip(n)) ? n : s;
    }

    /** Something for the overview: the arrival time, the time or the distance left. */
    private static boolean hasTrip(NavState s) { return s.eta != null || s.remainingTime != null || s.remainingDistance != null; }

    private boolean newerWaiting() { synchronized (lock) { return dirty || stopped; } }

    /** Is this picture one the dash does not have, on a link that still gets new ones? */
    private boolean isNew(byte[] content) {
        return content != null && content.length > 0 && imagesOffDash != taskDash && !ids.containsKey(Hex.of(Hex.md5(content)));
    }

    /** The fileId of a picture the dash has, 0 = it has not. */
    private int onDash(byte[] content) {
        Integer id = content == null ? null : ids.get(Hex.of(Hex.md5(content)));
        return id == null ? 0 : id;
    }

    /**
     * Make sure the dash has these images: the fileId of each (0: none), after uploading the new ones in one go.
     * null = no fileId is left for a new one and nothing was uploaded: the caller opens a new task
     * (renewed = it has just done that: then the image is left out instead).
     */
    private int[] place(Dash d, boolean renewed, byte[]... images) throws IOException {
        int[] got = new int[images.length];
        for (int round = 0; ; round++) {
            Set<Integer> inUse = new HashSet<>();
            List<FileTransfer.XFile> uploads = new ArrayList<>();
            List<String> newKeys = new ArrayList<>();
            exhausted = false;
            for (int i = 0; i < images.length; i++) got[i] = idFor(images[i], inUse, uploads, newKeys, renewed);
            if (exhausted && !renewed && imagesOffDash != d) {
                long now = Mono.ms();
                if (renewedAt != 0 && now - renewedAt < renewMinMs) {
                    // out of ids again so soon after a new task: not a ride, a fault. This update goes out with the images it has
                    imagesOff(d, "all fileIds used again " + (now - renewedAt) / 1000 + " s after a new task");
                } else {
                    renewedAt = now;
                    return null;
                }
            }
            if (uploads.isEmpty()) return got;
            List<FileTransfer.XFile> existed = new ArrayList<>();
            // for this try only: one that fails may have put its files on the dash all the same, and EXIST for them
            // at the next try says nothing about the old task
            boolean first = firstAfterRenew;
            firstAfterRenew = false;
            try {
                task.sendFiles(uploads, null, existed);
                imagesUploaded += uploads.size() - existed.size();
                refusals = lostInARow = 0;
            } catch (IOException | RuntimeException e) {
                for (String k : newKeys) { Integer id = ids.remove(k); if (id != null) freeIds.add(id); }
                if (e instanceof FileTransfer.Refused && ((FileTransfer.Refused) e).atStart && ++refusals >= REFUSALS_LOST) taskLost(d, (FileTransfer.Refused) e);
                throw e;
            }
            if (existed.isEmpty()) return got;
            if (allExist(first, uploads.size(), existed.size())) {
                // the new task did not bring a fresh id space: the dash kept the old task's files. Trying id after
                // id would only use them all up and lead to the next new task
                for (FileTransfer.XFile f : existed) ids.values().remove(f.fileId);
                imagesOff(d, "the dash answers EXIST in a new task");
                continue;       // once more round them: those without an image on the dash get none
            }
            // EXIST for a navigation fileId: the dash kept whatever it has under that id and did not take our
            // image. Not "already uploaded": that image failed. Its id is not used again in this task (it is
            // neither in ids nor in freeIds from here on) and the image goes out again under a new one.
            for (FileTransfer.XFile f : existed) {
                ids.values().remove(f.fileId);
                host.log("navigation: the dash answered EXIST for fileId " + f.fileId + ", image not uploaded; sending it again under another id");
            }
            if (round + 1 >= EXIST_ROUNDS) throw new IOException("the dash answers EXIST for every new navigation fileId; update not sent");
        }
    }

    /** BEGIN did not open a task: give the link back (nothing was open) and wait longer before each further try. */
    private long beginFailed(Dash d) {
        beginDash = d;
        long wait = beginBackoff.next();
        beginNotBefore = Mono.ms() + wait;
        host.releaseLink(false);
        return wait;
    }

    // ---------------------------------------------------------------- images

    /** What the turn image is made from: the source's arrow picture. A new key means a new image. */
    public static String turnKey(NavState s) {
        String key = s.maneuverPng == null ? "-" : Hex.of(Hex.md5(s.maneuverPng));
        key += "/" + s.maneuver + "/" + s.roundaboutExit;     // a source without a picture: the manoeuvre type and roundabout exit
        return key;
    }

    private byte[] turnImage(NavState s) {
        String key = turnKey(s);
        if (!key.equals(turnKey) || turnBytes == null) {
            turnBytes = renderer.turnImage(s);
            turnKey = key;
        }
        return turnBytes;
    }

    private byte[] roadImage(String text, int width, int height) {
        if (text == null || text.trim().isEmpty()) return null;
        String memo = width + "x" + height + " " + text;
        byte[] b = roadMemo.get(memo);
        if (b == null) {
            b = renderer.roadImage(text, width, height);
            if (roadMemo.size() >= 8) roadMemo.clear();
            if (b != null) roadMemo.put(memo, b);
        }
        return b;
    }

    /**
     * The pictures for the dash's two map pages, when the source knows the route and the rider's place. The whole
     * route is drawn once; the near view again when the rider comes near its edge (at most every
     * nearMinIntervalMs: each is a new image, so a new fileId and an upload), with its middle ahead of the rider.
     */
    private void mapViews(NavState s) {
        if (s.routeLat == null || s.routeLon == null || s.routeLat.length < 2 || Double.isNaN(s.posLat) || Double.isNaN(s.posLon)) {
            fitView = nearView = null;
            fitBytes = nearBytes = null;
            return;
        }
        if (fitView == null || fitView.lat != s.routeLat) {
            fitView = MapView.fit(s.routeLat, s.routeLon);
            fitBytes = renderer.mapImage(fitView, true);
            nearView = null;
        }
        long now = Mono.ms();
        if (nearView == null || nearView.fromMiddle(s.posLat, s.posLon) > nearEdgePx && now - nearAt >= nearMinIntervalMs) {
            double[] mid = Double.isNaN(s.heading) ? new double[] {s.posLat, s.posLon}
                    : MapView.ahead(s.posLat, s.posLon, s.heading, nearAheadPx * nearMetersPerPixel);
            MapView v = MapView.around(s.routeLat, s.routeLon, mid[0], mid[1], nearMetersPerPixel);
            byte[] b = renderer.mapImage(v, false);
            if (b != null || nearView == null) { nearView = v; nearBytes = b; nearAt = now; }
        }
    }

    /** The rider's mark is inside what the dash shows of this view. */
    private static boolean marked(MapView v, NavState s) {
        return v != null && v.fromMiddle(s.posLat, s.posLon) <= MapView.MARK_RADIUS;
    }

    /**
     * The overall screen changes with every minute and tenth of a mile: a new one (a new image, so a new
     * fileId and an upload) at most every overallMinIntervalMs, 60 s.
     */
    private byte[] overallImage(NavState s) {
        if (!hasTrip(s)) return null;
        String key = s.eta + "|" + s.remainingTime + "|" + s.remainingDistance;
        long now = Mono.ms();
        boolean timed = s.eta != null || s.remainingTime != null;
        // Google Maps gives no times while it looks for a new route: keep the picture that has them, or the one
        // without would stay for a minute; one without times gives way to the first that has them
        if (overallBytes != null && overallTimed && !timed) return overallBytes;
        if (overallBytes == null || !Objects.equals(key, overallKey) && (timed && !overallTimed || now - overallAt >= overallMinIntervalMs)) {
            byte[] b = renderer.overallImage(s);
            if (b != null) { overallBytes = b; overallKey = key; overallAt = now; overallTimed = timed; }
        }
        return overallBytes;
    }

    /** The fileId holding this content on the dash, allocating (and queueing the upload) when it is new. 0 = no image. */
    private int idFor(byte[] content, Set<Integer> inUse, List<FileTransfer.XFile> uploads, List<String> newKeys, boolean lastChance) {
        if (content == null || content.length == 0) return 0;
        String key = Hex.of(Hex.md5(content));
        Integer id = ids.get(key);              // also marks it as recently used
        if (id == null) {
            if (imagesOffDash != null && imagesOffDash == taskDash) return 0;
            if (!freeIds.isEmpty()) id = freeIds.poll();
            else if (nextId <= lastFileId) id = nextId++;
            else {
                // every id has been used in this task. Overwriting one is answered EXIST by the dash, so the
                // caller opens a new task instead; if that was done already in this update, go on without the image
                exhausted = true;
                if (lastChance && !outOfIds) { outOfIds = true; host.log("navigation: no fileId left for a new image in this task"); }
                return 0;
            }
            ids.put(key, id);
            newKeys.add(key);
            uploads.add(FileTransfer.XFile.nav(id, content));
        }
        inUse.add(id);
        return id;
    }
}
