package dev.herdr.android;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.QuoteSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The right panel (factory-r8f, the settled preview): two tabs for the agent
 * on screen. Overview is its own status doc (~/deacon/work/..., DocModel),
 * drawn as Markdown with its age by its machine's clock, or an honest "No
 * overview yet". Tasks is its project's epic and bead tree; a bead opens in
 * place as one Markdown plan with its comments under it (comments only
 * here), and a worker's own bead opens first. All text is selectable
 * ({@link SelectableText}) and copied by itself; Quote hands it to the draft.
 *
 * <p>Its reads go through {@link PanelSync} (the sync engine, factory-9zz.14):
 * the machine's whole beads mirror and the agent's doc are kept on disk, drawn
 * at once and refreshed in the background, what shows first; a cold screen
 * reads even while Wolf types, background reads wait for him. Only a bead the
 * mirror does not have yet is read alone, as before, while the panel shows,
 * the app is in front and Wolf is not typing. The deacon's Tasks list every
 * machine's projects. A redraw waits while text is selected, so a selection
 * is never pulled out from under a finger.
 */
final class WorkPanel {
    static final long TICK_MS = 1_000;

    /** What the activity gives the panel. */
    interface Host {
        /** One phone op on the connection on screen; blocks; throws HostSwitched once it is another's. */
        String op(String json);
        void note(String text);
        /** Puts {@code text}, quoted, in the draft of the agent on screen (never sends). */
        void quote(String header, String text);
        /**
         * Opens {@code path} in the native file viewer of saved host
         * {@code hostId}: the doc's own machine, which need not be the one on screen.
         */
        void openFile(String hostId, String path);
        /** Opens a web link (http/https), as the terminal's links open. */
        void openLink(String url);
        /** The keyboard is up or a draft is in the composer. */
        boolean typing();
        /**
         * The machine on screen as the sync engine keys it (PanelSync.keyFor): proven by its
         * connection, live-only for a refused profile, null until proven. Asked every tick, as
         * the proof can come after the panes were drawn.
         */
        MachineKey machine();
        /** The cover's panel was closed (× or Back). */
        void closed();
        /** Shows terminal {@code id} of the machine on screen (the agent working on a bead). */
        void focus(String id);
        /** The cover: how much of the full page shows while a finger drags it back toward the right. */
        void coverDrag(float visible);
        /** The cover: the drag's release settles the page open again or off screen. */
        void coverSettled(boolean open);
    }

    private final Activity activity;
    private final GpuiChrome chrome;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService thread = Executors.newSingleThreadExecutor(task -> {
        Thread t = new Thread(task, "herdr-panel");
        t.setDaemon(true);
        return t;
    });
    private final LinearLayout root, tabs, body;
    private final ScrollView scroll;
    private final TextView overviewTab, tasksTab, close;
    /** The overview's age, at the right of the tab row. */
    private TextView age;
    /** The panel's type (review P1-4): 14sp body on 20dp lines, 16dp sides, 14sp tabs. */
    static final float BODY_SP = 14f, TAB_SP = 14f;
    static final int LINE_DP = 20, SIDE_DP = 16, BOTTOM_DP = 64;
    /**
     * Tasks' own tokens (Wolf): small equal sides, dense rows, a round marker,
     * each level indented by one step; the plan and "N closed" start at the title.
     */
    static final int TASKS_SIDE_DP = 12, TASK_ROW_DP = 24, TASK_PAD_DP = 2, MARK_DP = 8, MARK_GAP_DP = 10, INDENT_DP = 14,
            TITLE_AT_DP = MARK_DP + MARK_GAP_DP;
    /** Loading, drawn as what comes: a Tasks row (title and progress), a doc's lines, a plan's lines. */
    static final Skeleton.Shape TASK_SHAPE = new Skeleton.Shape(TASK_ROW_DP + 2 * TASK_PAD_DP, TITLE_AT_DP, true),
            TEXT_SHAPE = new Skeleton.Shape(LINE_DP, 0, false);
    private PauseWatch pauses;

    // What is on screen.
    private PanelModel.Agent agent;
    private String hostId = "", machine = "";
    private PanelModel.Tab tab = PanelModel.Tab.OVERVIEW;
    private boolean shown, paused, inFlight;
    private final int[] scrollOf = new int[2];

    // What was read, per machine and agent (doc) or project (stores).
    private final Map<String, DocModel.Read> docs = new HashMap<>();
    private final Map<String, String> docErrors = new HashMap<>();
    private Map<String, BeadsModel.Store> stores = new HashMap<>();
    private String storesHost = "", storesError;
    private long storesAt = -1;
    /** When the beads drawn were read, while that is old enough to say (wall clock; 0: fresh). */
    private long storesKeptAt;
    /** Each bead's last read (plan and comments together), kept across opens and restarts. */
    private final BeadCache cache;
    /** The sync engine's view of the panel's machine: its beads mirror and its agents' docs. */
    private final PanelSync sync;
    /** The machine's beads as last asked of the engine (null before the first ask). */
    private PanelSync.Beads beadsNow;
    /** The deacon's Tasks: projects unfolded, and beads opened or folded, per machine and project. */
    private final Set<String> deaconProjects = new HashSet<>();
    private final Map<String, Set<String>> deaconOpen = new HashMap<>(), deaconFolded = new HashMap<>();
    /** Beads read this open, beads confirmed with bd, and the one being read. */
    private final Set<String> refreshed = new HashSet<>(), confirmed = new HashSet<>();
    /** Beads whose read alone failed, waiting before they are read again (never back to back). */
    private final ReadBackoff backoff = new ReadBackoff();
    private String reading = "";
    /** When a bead was opened (elapsed), and which of its firsts were logged. */
    private final Map<String, Long> openedAt = new HashMap<>();
    private final Set<String> loggedPlan = new HashSet<>(), loggedComments = new HashSet<>();
    private List<? extends FleetTree.Member> members = java.util.Collections.emptyList();
    private final Set<String> folded = new HashSet<>(), open = new HashSet<>();
    private String ownOpened = "";
    private String drawn = null;
    private boolean pending;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            main.removeCallbacks(this);
            if (!shown) return;
            step();
            redraw(false);
            main.postDelayed(this, TICK_MS);
        }
    };

    private final LinearLayout trailing;
    /** The text, with the header laid over its top (its 48 dp targets reach into the text's first rows). */
    private final FrameLayout stack;
    static final int TARGET_DP = 48;

    WorkPanel(Activity activity, GpuiChrome chrome, Host host) {
        this.activity = activity;
        this.chrome = chrome;
        this.host = host;
        cache = BeadCache.in(activity);
        thread.execute(cache::load);
        sync = PanelSync.create(activity, host::op, host::typing);
        sync.onChange(() -> redraw(false));
        root = new CoverPage(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(chrome.panel);
        root.setVisibility(View.GONE);
        tabs = new LinearLayout(activity);
        tabs.setGravity(Gravity.CENTER_VERTICAL);
        tabs.setPadding(dp(12), 0, dp(4), 0);
        overviewTab = tab("Overview", PanelModel.Tab.OVERVIEW);
        tasksTab = tab("Tasks", PanelModel.Tab.TASKS);
        tabs.addView(overviewTab, new LinearLayout.LayoutParams(-2, -1));
        LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(-2, -1);
        second.setMarginStart(dp(16));
        tabs.addView(tasksTab, second);
        tabs.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
        age = ActionSheet.label(activity, "", 12, chrome.onSurfaceVariant);
        age.setSingleLine(true);
        age.setVisibility(View.GONE);
        // "updated …" to the pin's glyph: the same small gap as the pin to the ⋮ (Wolf 11-22).
        // As tall as the strip and centred in its drawn bar, like the pin and the ⋮ beside it (Wolf 11-22).
        LinearLayout.LayoutParams ageAt = new LinearLayout.LayoutParams(-2, -1);
        age.setGravity(Gravity.CENTER_VERTICAL);
        ageAt.setMarginEnd(dp(PinButton.GLYPH_GAP_DP - (PinButton.WIDTH_DP - 20) / 2));
        tabs.addView(age, ageAt);
        close = ActionSheet.label(activity, "×", 20, chrome.onSurfaceVariant);
        close.setGravity(Gravity.CENTER);
        close.setBackground(ActionSheet.ripple(chrome));
        close.setContentDescription("Close the work panel");
        close.setOnClickListener(v -> host.closed());
        tabs.addView(close, new LinearLayout.LayoutParams(dp(48), -1));
        // The app's own top-right controls (pin, ⋮) when the panel is docked: the far right of the whole screen.
        trailing = new LinearLayout(activity);
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        tabs.addView(trailing, new LinearLayout.LayoutParams(-2, -1));
        // Exactly the terminal's tab row (WorkPanelLayout.TOP_BAR_DP): both bars end on one line.
        // The row itself is a 48 dp target strip laid over the text, drawn only in its top
        // TOP_BAR_DP (and the rule under it): its buttons take a finger in the strip below the
        // bar too, while a touch there off any button falls through to the text (t42y C3).
        int bar = dp(WorkPanelLayout.TOP_BAR_DP), reach = Math.max(bar, dp(TARGET_DP));
        android.graphics.drawable.LayerDrawable band = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[] {
                        new android.graphics.drawable.ColorDrawable(chrome.panel),
                        new android.graphics.drawable.ColorDrawable(chrome.outline)});
        band.setLayerInset(0, 0, 0, 0, reach - bar);
        band.setLayerInset(1, 0, bar, 0, reach - bar - 1);
        tabs.setBackground(band);
        for (View v : new View[] {overviewTab, tasksTab, close, age}) v.setPadding(v.getPaddingLeft(), 0, v.getPaddingRight(), reach - bar);
        stack = new FrameLayout(activity);
        root.addView(stack, new LinearLayout.LayoutParams(-1, 0, 1));
        scroll = new ScrollView(activity);
        body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(SIDE_DP), dp(8), dp(SIDE_DP), dp(8));
        // The composer's icons float over the panel's bottom right (no bar): the
        // text scrolls under them, and its end scrolls clear of them (review A6).
        scroll.setPadding(0, 0, 0, dp(BOTTOM_DP));
        scroll.setClipToPadding(false);
        scroll.addView(body, new FrameLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams textAt = new FrameLayout.LayoutParams(-1, -1);
        textAt.topMargin = bar + 1;
        stack.addView(scroll, textAt);
        stack.addView(tabs, new FrameLayout.LayoutParams(-1, reach, Gravity.TOP));
    }

    View view() {
        return root;
    }

    /**
     * Room at the bottom of the panel's text for the composer's icon cluster
     * floating over it ({@code null}: it doesn't cover the panel). Measured on
     * screen, from the cluster's top to the scroll's own bottom, so the
     * gesture inset and the cluster's margin below it count too (review C1:
     * the cluster's height alone left the last lines under it). The scroll's
     * own padding, never added to the body's.
     */
    void clearCluster(View cluster) {
        int bottom = dp(BOTTOM_DP);
        if (cluster != null && cluster.getVisibility() == View.VISIBLE && scroll.getHeight() > 0) {
            int[] at = new int[2], over = new int[2];
            scroll.getLocationOnScreen(at);
            cluster.getLocationOnScreen(over);
            bottom = clearance(at[1] + scroll.getHeight(), over[1], dp(CLEAR_GAP_DP), bottom);
        }
        if (scroll.getPaddingBottom() == bottom) return;
        scroll.setPadding(0, 0, 0, bottom);
    }

    /** The space above the cluster's top the text clears by. */
    static final int CLEAR_GAP_DP = 8;

    /** The padding that lets the text's end scroll above a cluster whose top is at {@code clusterTop} (px, on screen). */
    static int clearance(int scrollBottom, int clusterTop, int gapPx, int leastPx) {
        return Math.max(leastPx, scrollBottom - clusterTop + gapPx);
    }

    /** Where the activity docks its top-right controls while the panel sits beside the terminal. */
    LinearLayout trailing() {
        return trailing;
    }

    /** Follows {@code activity}'s pauses: nothing reads while it is not in front. */
    void attach() {
        if (pauses != null) return;
        pauses = PauseWatch.on(activity, () -> { paused = true; sync.paused(true); },
                () -> { paused = false; sync.paused(false); main.post(tick); });
    }

    void detach() {
        if (pauses != null) pauses.stop(activity);
        pauses = null;
        shown = false;
        sync.paused(true);
        main.removeCallbacksAndMessages(null);
        thread.shutdownNow();
    }

    /** Shown or not (the cover opens it; the split always shows it); {@code closable}: the cover's ×. */
    void show(boolean on, boolean closable) {
        close.setVisibility(closable ? View.VISIBLE : View.GONE);
        onCover = closable;
        if (on == shown) return;
        // Folding, unfolding or closing keeps where this tab was read to.
        if (!on) scrollOf[tab.ordinal()] = scroll.getScrollY();
        shown = on;
        root.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) { redraw(true); main.post(tick); }
        else main.removeCallbacks(tick);
    }

    boolean shown() {
        return shown;
    }

    /** Shown as the cover's full page (the × shows): a sideways drag toward the right sends it away. */
    private boolean onCover;

    /**
     * The page's own drag back toward the right, on the cover only. It takes
     * a gesture only once it is clearly sideways and rightward past the touch
     * slop, never while text is selected (the handles are the selection's),
     * and never once the scroll has the gesture (it disallows our intercept
     * from then on). A tap, a scroll and a long press are left to the content.
     */
    private final class CoverPage extends LinearLayout {
        private final int slop;
        private float downX, downY;
        private boolean dragging;
        private android.view.VelocityTracker speed;

        CoverPage(android.content.Context context) {
            super(context);
            slop = android.view.ViewConfiguration.get(context).getScaledTouchSlop();
        }

        private void track(MotionEvent e) {
            if (speed == null) speed = android.view.VelocityTracker.obtain();
            MotionEvent raw = MotionEvent.obtain(e);
            raw.setLocation(e.getRawX(), e.getRawY());
            speed.addMovement(raw);
            raw.recycle();
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            if (!onCover || !shown) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    dragging = false;
                    if (speed != null) speed.clear();
                    track(e);
                    return false;
                case MotionEvent.ACTION_MOVE:
                    track(e);
                    float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                    if (WorkPanelLayout.coverPageClaims(dx, dy, slop, () -> SelectableText.anySelected(body))) {
                        dragging = true;
                        return true;
                    }
                    return false;
                default:
                    return false;
            }
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!dragging) return super.onTouchEvent(e);
            track(e);
            int widthDp = Math.round(getWidth() / density());
            float visible = WorkPanelLayout.coverDismissing((e.getRawX() - downX) / density(), widthDp);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    host.coverDrag(visible);
                    return true;
                case MotionEvent.ACTION_UP:
                    speed.computeCurrentVelocity(1000);
                    dragging = false;
                    host.coverSettled(WorkPanelLayout.coverOpens(visible, speed.getXVelocity() / density()));
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    host.coverSettled(true);
                    return true;
                default:
                    return true;
            }
        }

        private float density() {
            return getResources().getDisplayMetrics().density;
        }
    }

    /**
     * The agent on screen, its machine (the saved host and its name) and that
     * machine's live members (who works on which bead). Cheap when unchanged.
     */
    void select(PanelModel.Agent next, String hostId, String machine, List<? extends FleetTree.Member> members) {
        this.members = members == null ? java.util.Collections.emptyList() : members;
        sync.select(host.machine(), machine);
        String was = agent == null ? "" : agent.key() + this.hostId;
        String now = next == null ? "" : next.key() + (hostId == null ? "" : hostId);
        this.machine = machine == null ? "" : machine;
        if (was.equals(now)) return;
        if (!this.hostId.equals(hostId == null ? "" : hostId)) {
            stores = new HashMap<>();
            storesAt = -1;
            storesKeptAt = 0;
            storesError = null;
            beadsNow = null;
            visible.clear();
            refreshed.clear();
            confirmed.clear();
            backoff.clear();
        }
        this.hostId = hostId == null ? "" : hostId;
        agent = next;
        scrollOf[0] = scrollOf[1] = 0;
        ownOpened = "";
        redraw(true);
        main.post(tick);
    }

    /** Back: a selection first, then (the cover) the panel. True when it did something. */
    boolean back() {
        if (SelectableText.clearAll(body)) return true;
        return false;
    }

    // ---- reading ----

    private String docKey() {
        return agent == null || agent.doc() == null ? null : hostId + "\n" + agent.doc();
    }

    /**
     * The engine's reads (it gates them itself: what shows first, a cold screen
     * even while Wolf types), then, one at a time and never while he types, a
     * bead the mirror does not have yet.
     */
    private void step() {
        if (agent == null) return;
        sync.select(host.machine(), machine);
        syncReads();
        sync.tick();
        if (inFlight || paused || host.typing()) return;
        if (PanelModel.tab(tab, agent) == PanelModel.Tab.TASKS && !deacon()) {
            for (String id : open) {
                if (mirrored(id)) continue;
                String bead = beadKey(id);
                if (backoff.waiting(bead, SystemClock.elapsedRealtime())) continue;
                BeadCache.Entry kept = cache.get(bead);
                String fp = storeFp(id);
                // Kept: shown at once; read again once per open when it is not fresh, and whenever its store moved.
                boolean stale = BeadCache.Entry.stale(kept, refreshed.contains(bead), System.currentTimeMillis(),
                        BEAD_FRESH_MS, fp);
                if (stale) { refreshed.add(bead); readBead(id, false); return; }
                BeadsModel.Detail d = BeadCache.detail(kept.text);
                if (d.error == null && d.maybeStale && confirmed.add(bead)) { readBead(id, true); return; }
            }
            // Then the beads in view, one at a time, so a tap on one finds it read: each once per open,
            // and only when its kept read is older than PREFETCH_MS.
            for (String id : visible) {
                if (mirrored(id)) continue;
                String bead = beadKey(id);
                if (backoff.waiting(bead, SystemClock.elapsedRealtime())) continue;
                BeadCache.Entry kept = cache.get(bead);
                if (!BeadCache.Entry.readAhead(kept, refreshed.contains(bead), System.currentTimeMillis(), PREFETCH_MS)) continue;
                refreshed.add(bead);
                readBead(id, false);
                return;
            }
        }
    }

    /** What shows is asked of the engine as VISIBLE, the other tab as PREFETCH, so a switch lands warm. */
    private void syncReads() {
        boolean overview = PanelModel.tab(tab, agent) == PanelModel.Tab.OVERVIEW;
        String name = agent.doc(), key = docKey();
        if (name != null) {
            PanelSync.Doc d = sync.doc(name, overview ? SyncEngine.Priority.VISIBLE : SyncEngine.Priority.PREFETCH);
            if (d.read != null) docs.put(key, d.read);
            if (d.error != null) docErrors.put(key, d.error);
            else docErrors.remove(key);
        }
        if (!agent.hasTasks()) return;
        SyncEngine.Priority beads = overview ? SyncEngine.Priority.PREFETCH : SyncEngine.Priority.VISIBLE;
        if (deacon()) sync.everywhere(beads);
        else syncStores(beads);
    }

    private boolean deacon() {
        return agent != null && "deacon".equals(agent.role);
    }

    /** How old kept beads may be before they say their age. */
    static final long BEADS_AGE_SHOWN_MS = 2 * SyncEngine.Kind.BEADS.ttlMs;

    /**
     * The machine's beads from the engine's mirror, into the fields the tree
     * draws from; nothing changes while nothing is kept and nothing is wrong
     * (the skeleton's rule).
     */
    private void syncStores(SyncEngine.Priority priority) {
        PanelSync.Beads b = sync.beads(PanelSync.HERE, priority);
        beadsNow = b;
        if (b.loading()) return;
        stores = b.stores();
        storesHost = hostId;
        storesAt = 0;
        storesError = b.error;
        // Kept beads say how old they are once they are older than a fresh read would be.
        storesKeptAt = b.atMs > 0 && System.currentTimeMillis() - b.atMs > BEADS_AGE_SHOWN_MS ? b.atMs : 0;
    }

    /** The mirror has this bead: it opens with no read of its own. */
    private boolean mirrored(String id) {
        return beadsNow != null && beadsNow.bead(storeOf(id), id) != null;
    }

    /** A bead's plan and comments: from the machine's mirror, else the last read of it alone. */
    private BeadCache.Entry kept(String id) {
        BeadCache.Entry m = beadsNow == null ? null : beadsNow.bead(storeOf(id), id);
        return m != null ? m : cache.get(beadKey(id));
    }

    /** A kept read this young is not read again on open. */
    static final long BEAD_FRESH_MS = 20_000;
    /** Beads in view are read ahead when their kept read is older than this; at most {@link #PREFETCH} of them. */
    static final long PREFETCH_MS = 5 * 60_000;
    static final int PREFETCH = 8;
    /** The open beads' ids in view, top first, as last drawn: what is read ahead. */
    private final List<String> visible = new java.util.ArrayList<>();

    private String storeOf(String id) {
        String store = BeadsModel.storeOf(agent.project, id, stores);
        return store == null ? agent.project : store;
    }

    private String beadKey(String id) {
        return BeadCache.key(hostId, storeOf(id), id);
    }

    /** The fingerprint of the store a bead is in, as the last stores read saw it ("" unknown). */
    private String storeFp(String id) {
        BeadsModel.Store store = stores.get(storeOf(id));
        return store == null || store.fp == null ? "" : store.fp;
    }

    /** A bead was opened: timed from now, and read at once even if its last read failed. */
    private void opened(String id) {
        openedAt.put(id, SystemClock.elapsedRealtime());
        backoff.forget(beadKey(id));
    }

    /** One bead's plan and comments together, in one exec; kept, then drawn. */
    private void readBead(String id, boolean confirm) {
        JSONObject op = json("beads.read");
        put(op, "project", storeOf(id));
        put(op, "id", id);
        if (confirm) put(op, "confirm", true);
        String key = beadKey(id), fp = storeFp(id);
        reading = key;
        run(op, reply -> {
            reading = "";
            String text = textOf(reply);
            if (text == null) {
                // A failed read keeps what was kept; with nothing kept, it says why. Either way it
                // waits before it is read again: with nothing kept it is still stale.
                if (cache.get(key) == null) beadErrors.put(key, errorOf(reply));
                backoff.failed(key, SystemClock.elapsedRealtime());
                return;
            }
            backoff.forget(key);
            beadErrors.remove(key);
            cache.put(key, new BeadCache.Entry(text, System.currentTimeMillis(), fp), thread);
        });
    }

    private final Map<String, String> beadErrors = new HashMap<>();

    /** Runs {@code op} on the panel's thread; {@code done} gets the reply (null: unreachable) on the main thread. */
    private void run(JSONObject op, java.util.function.Consumer<JSONObject> done) {
        inFlight = true;
        String asked = hostId;
        String json = op.toString();
        thread.execute(() -> {
            JSONObject reply;
            try {
                reply = new JSONObject(host.op(json));
            } catch (HostSwitched gone) {
                reply = null;
            } catch (RuntimeException | JSONException e) {
                reply = new JSONObject();
                put(reply, "error", OpTiming.reason("panel", e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e)));
            } catch (LinkageError e) {
                reply = null;
            }
            JSONObject answer = reply;
            main.post(() -> {
                inFlight = false;
                if (!asked.equals(hostId)) return;
                if (answer != null) done.accept(answer);
                redraw(false);
                main.post(tick);
            });
        });
    }

    private static String textOf(JSONObject reply) {
        if (!reply.optBoolean("queued", false) || reply.has("error")) return null;
        return reply.optString("text", "");
    }

    private static String errorOf(JSONObject reply) {
        String e = reply.optString("error", "");
        return e.isEmpty() ? "can't reach the machine" : e;
    }

    private static JSONObject json(String op) {
        JSONObject o = new JSONObject();
        put(o, "op", op);
        return o;
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (JSONException impossible) {
            // A plain key and value always go in.
        }
    }

    // ---- drawing ----

    private TextView tab(String label, PanelModel.Tab which) {
        TextView view = ActionSheet.label(activity, label, TAB_SP, chrome.onSurfaceVariant);
        view.setGravity(Gravity.CENTER);
        // A very narrow panel clips its labels on one line (even part of "Tasks"), never wraps
        // them or grows the bar (Wolf 11-22).
        view.setSingleLine(true);
        view.setMaxLines(1);
        view.setEllipsize(null);
        view.setHorizontallyScrolling(true);
        view.setOnClickListener(v -> {
            if (tab == which) return;
            scrollOf[tab.ordinal()] = scroll.getScrollY();
            tab = which;
            redraw(true);
            main.post(tick);
        });
        return view;
    }

    /** Redraws when what shows changed; never under a selection (it waits, and redraws once it ends). */
    private void redraw(boolean force) {
        if (!shown) return;
        PanelModel.Tab now = PanelModel.tab(tab, agent);
        String sig = signature(now);
        if (!force && sig.equals(drawn) && !pending) return;
        // Never under a selection: it waits, and draws once the selection ends (the tick checks).
        if (!force && SelectableText.anySelected(body)) { pending = true; return; }
        pending = false;
        drawn = sig;
        boolean tasks = agent != null && agent.hasTasks();
        tasksTab.setVisibility(tasks ? View.VISIBLE : View.GONE);
        styleTab(overviewTab, now == PanelModel.Tab.OVERVIEW);
        styleTab(tasksTab, now == PanelModel.Tab.TASKS);
        int y = force ? scrollOf[now.ordinal()] : scroll.getScrollY();
        body.removeAllViews();
        int side = dp(now == PanelModel.Tab.TASKS ? TASKS_SIDE_DP : SIDE_DP);
        if (body.getPaddingLeft() != side) body.setPadding(side, body.getPaddingTop(), side, body.getPaddingBottom());
        showAge("", true);
        if (agent == null) body.addView(dim("Open an agent to see its overview and tasks."));
        else if (now == PanelModel.Tab.OVERVIEW) overview();
        else tasks();
        scroll.post(() -> scroll.scrollTo(0, y));
    }

    private String signature(PanelModel.Tab now) {
        StringBuilder s = new StringBuilder(now.name()).append('|').append(agent == null ? "" : agent.key()).append('|').append(hostId);
        String key = docKey();
        DocModel.Read d = key == null ? null : docs.get(key);
        if (d != null) s.append('|').append(d.key).append('|').append(DocModel.freshness(d).text);
        if (key != null) s.append('|').append(docErrors.get(key));
        // Anything the engine changed (the deacon's other machines too).
        s.append('|').append(sync.version()).append(deaconProjects).append(deaconOpen).append(deaconFolded);
        if (now == PanelModel.Tab.TASKS) {
            for (Map.Entry<String, BeadsModel.Store> e : stores.entrySet()) s.append('|').append(e.getKey()).append(e.getValue().fp);
            // storesAt too: a read that answers with no stores and no error still ends the skeleton (t46v).
            s.append('|').append(storesError).append(folded).append(open).append(storesKeptAt).append('|').append(storesAt);
            long nowMs = System.currentTimeMillis();
            for (String id : open) {
                String bead = beadKey(id);
                BeadCache.Entry kept = kept(id);
                s.append('|').append(kept == null ? "-" : kept.atMs + BeadCache.age(kept.atMs, nowMs));
                s.append(reading.equals(bead)).append(beadErrors.get(bead));
            }
        }
        return s.toString();
    }

    private void styleTab(TextView view, boolean selected) {
        view.setTextColor(selected ? chrome.onSurface : chrome.onSurfaceVariant);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        // The tab on screen: a 2dp accent underline under its label (review P1-4).
        android.graphics.drawable.GradientDrawable line = new android.graphics.drawable.GradientDrawable();
        line.setColor(chrome.primary);
        android.graphics.drawable.LayerDrawable under = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[] {line});
        under.setLayerGravity(0, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL);
        under.setLayerHeight(0, dp(2));
        // Under the label, at the bar's bottom, not the 48 dp target's.
        under.setLayerInsetBottom(0, Math.max(0, dp(TARGET_DP) - dp(WorkPanelLayout.TOP_BAR_DP)));
        view.setBackground(selected ? under : null);
        view.setSelected(selected);
        view.setContentDescription(view.getText() + (selected ? ", selected tab" : ", tab"));
    }

    private void overview() {
        String name = agent.doc();
        if (name == null) {
            body.addView(heading("No overview yet"));
            body.addView(dim(agent.label + " has no project or name to keep a doc by."));
            return;
        }
        String key = docKey();
        DocModel.Read d = docs.get(key);
        String error = docErrors.get(key);
        if (d == null) {
            body.addView(error != null ? dim("Can't read the overview: " + error) : new Skeleton(activity, chrome, 8, TEXT_SHAPE));
            return;
        }
        if (d.missing) {
            body.addView(heading("No overview yet"));
            body.addView(dim(agent.label + " hasn't written its doc. It would live at " + DocModel.path(name) + " on " + machine + "."));
            return;
        }
        DocModel.Freshness f = DocModel.freshness(d);
        // Its age sits in the tab row, not a row of its own (review P1-4).
        showAge(f.text + (error != null ? " · can't read it now" : ""), f.level == DocModel.Level.OK && error == null);
        String header = DocModel.header(agent.label + "'s overview", name, machine, d.rev, d.rev, d.mtime);
        body.addView(markdown(d.text, header));
    }

    private void tasks() {
        if (deacon()) { deaconTasks(); return; }
        // The kept mirror first, so its beads (not "No epics or beads") draw on the first frame (t46v).
        syncStores(SyncEngine.Priority.VISIBLE);
        Map<String, BeadsModel.ProjectBeads> byProject = BeadsModel.projectBeads(stores);
        BeadsModel.ProjectBeads mine = byProject.get(agent.project);
        if (stores.isEmpty() && storesAt < 0 && storesError == null) { body.addView(new Skeleton(activity, chrome, 6, TASK_SHAPE)); return; }
        // Kept beads show at once, with how old they are (no dots while a newer read is out).
        if (storesKeptAt > 0) body.addView(dim("beads from " + BeadCache.age(storesKeptAt, System.currentTimeMillis())));
        if (storesError != null) body.addView(warn("Can't read the beads now: " + storesError + (mine != null ? " · showing the last read" : "")));
        if (mine == null || mine.beads == null || mine.beads.isEmpty()) {
            body.addView(dim(mine != null && mine.error != null ? mine.error : "No epics or beads in " + agent.project + "'s store."));
            return;
        }
        List<BeadsModel.Node> roots = BeadsModel.beadTree(mine.beads);
        // A worker's own bead first: its parents unfolded, its plan open, scrolled to it.
        String own = agent.bead;
        if (own != null && !own.equals(ownOpened)) {
            ownOpened = own;
            for (String p : PanelModel.parentsOf(roots, own)) folded.remove(p);
            if (open.add(own)) opened(own);
            main.post(tick);
        }
        View ownRow = null;
        visible.clear();
        for (PanelModel.Row r : PanelModel.rows(roots, folded, open)) {
            if (!"closed".equals(r.node.bead.status) && !r.epic && visible.size() < PREFETCH) visible.add(r.node.bead.id);
            View row = row(r, here());
            body.addView(row);
            if (r.node.bead.id.equals(own)) ownRow = row;
            if (r.open) body.addView(plan(r, here()));
            if (r.closedAfter > 0) {
                TextView closed = dim(r.closedAfter + " closed");
                closed.setPadding(dp(INDENT_DP * (r.depth + 1) + TITLE_AT_DP), 0, 0, dp(TASK_PAD_DP));
                body.addView(closed);
            }
        }
        View target = ownRow;
        if (target != null && scrollOf[1] == 0) scroll.post(() -> scroll.scrollTo(0, target.getTop()));
    }

    /**
     * Where a row's bead is: its project, the open and folded sets it toggles,
     * the live agents who may work on it, and how its plan is found (its mirror,
     * else a read of it alone). The agent's own project is {@link #here}; the
     * deacon's Tasks make one per machine and project.
     */
    private static final class Where {
        final String project;
        final Set<String> open, folded;
        final List<? extends FleetTree.Member> members;
        final java.util.function.Function<String, BeadCache.Entry> kept;
        final java.util.function.Function<String, String> key;
        /** A bead the mirror lacks is read alone here (step()); elsewhere it waits for the mirror's next read. */
        final boolean readsAlone;

        Where(String project, Set<String> open, Set<String> folded, List<? extends FleetTree.Member> members,
                java.util.function.Function<String, BeadCache.Entry> kept, java.util.function.Function<String, String> key,
                boolean readsAlone) {
            this.readsAlone = readsAlone;
            this.project = project;
            this.open = open;
            this.folded = folded;
            this.members = members;
            this.kept = kept;
            this.key = key;
        }
    }

    private Where here() {
        return new Where(agent.project, open, folded, members, this::kept, this::beadKey, true);
    }

    private View row(PanelModel.Row r, Where at) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(TASK_ROW_DP));
        row.setPadding(dp(INDENT_DP * r.depth), dp(TASK_PAD_DP), 0, dp(TASK_PAD_DP));
        // A round marker in its status's colour (Wolf: circles, no disclosure triangles).
        String status = r.node.bead.status;
        View mark = new View(activity);
        android.graphics.drawable.GradientDrawable dot = new android.graphics.drawable.GradientDrawable();
        dot.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        dot.setColor("closed".equals(status) ? GpuiChrome.withAlpha(chrome.onSurfaceVariant, 0x66)
                : "in_progress".equals(status) ? chrome.status("working") : chrome.status("idle"));
        mark.setBackground(dot);
        LinearLayout.LayoutParams markAt = new LinearLayout.LayoutParams(dp(MARK_DP), dp(MARK_DP));
        markAt.setMarginEnd(dp(MARK_GAP_DP));
        row.addView(mark, markAt);
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView title = ActionSheet.label(activity, r.node.bead.title, r.epic ? 14 : 13, chrome.onSurface);
        title.setMaxLines(3);
        title.setEllipsize(TextUtils.TruncateAt.END);
        if (r.epic) title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        words.addView(title);
        if (!r.progress.isEmpty()) {
            TextView progress = dim(r.progress);
            progress.setPadding(0, 0, 0, 0);
            words.addView(progress);
        }
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        row.setBackground(ActionSheet.ripple(chrome));
        String id = r.node.bead.id;
        boolean kids = !r.node.children.isEmpty() || r.node.closed > 0;
        List<FleetTree.Member> on = PanelModel.assignees(at.members, id, at.project);
        row.setContentDescription(r.node.bead.title + ", " + status.replace('_', ' ')
                + (r.progress.isEmpty() ? "" : ", " + r.progress)
                + (r.open ? ". Tap to close it" : ". Tap to open its plan" + (kids && r.folded ? " and its beads" : "")
                        + (on.size() == 1 ? " and show the agent on it" : "")));
        // The title opens it (its plan, and its beads), and the same tap again closes it.
        row.setOnClickListener(v -> {
            if (PanelModel.toggle(id, kids, at.open, at.folded)) {
                // Timed from this tap (its first draw after the tap is logged).
                opened(id);
                loggedPlan.remove(id);
                loggedComments.remove(id);
                if (on.size() == 1) host.focus(on.get(0).id);
            } else {
                openedAt.remove(id);
            }
            redraw(true);
            main.post(tick);
        });
        return row;
    }

    private View plan(PanelModel.Row r, Where at) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(INDENT_DP * r.depth + TITLE_AT_DP), dp(2), 0, dp(8));
        String id = r.node.bead.id, key = at.key.apply(id);
        // Who works on it, when it is more than one: named, each a tap away (one is focused on the tap itself).
        List<FleetTree.Member> on = PanelModel.assignees(at.members, id, at.project);
        if (on.size() > 1) box.addView(workedOnBy(on));
        BeadCache.Entry kept = at.kept.apply(id);
        if (kept == null) {
            String error = beadErrors.get(key);
            // Nothing reads a bead alone on another machine: say so rather than a skeleton that never ends.
            box.addView(error != null ? warn("Can't read it: " + error)
                    : at.readsAlone ? new Skeleton(activity, chrome, 3, TEXT_SHAPE) : dim("Its plan comes with that machine's next read."));
            return box;
        }
        BeadsModel.Detail d = BeadCache.detail(kept.text);
        if (d.error != null) { box.addView(warn(d.error)); return box; }
        String doc = PanelModel.plan(d);
        String header = DocModel.beadHeader(id, d.title, null, null, d.updatedAt, d.rev);
        if (doc.isEmpty()) box.addView(dim(PanelModel.noPlan(r.node)));
        else box.addView(markdown(doc, header));
        logFirst(loggedPlan, id, "plan", kept);
        BeadsModel.Comments c = BeadCache.comments(kept.text);
        if (c.error != null) box.addView(warn("Can't read its comments: " + c.error));
        if (!c.list.isEmpty()) {
            box.addView(heading("Comments"));
            for (BeadsModel.Comment comment : c.list) {
                box.addView(dim(PanelModel.byLine(comment)));
                box.addView(markdown(comment.text, DocModel.beadHeader(id, d.title, comment.author, comment.at, d.updatedAt, d.rev)));
            }
        }
        if (c.error == null) logFirst(loggedComments, id, "comments", kept);
        // Honest freshness: how old this read is, and whether a newer one is on its way.
        String age = BeadCache.age(kept.atMs, System.currentTimeMillis())
                + (d.maybeStale ? " · from the store's export" : "");
        box.addView(dim(age));
        return box;
    }

    /**
     * The deacon's Tasks (Wolf, 11-22: "every task everywhere"): each machine
     * its core reaches, then each project there with open work, folded to one
     * row until tapped; unfolded, that project's tree as Tasks draws it, every
     * bead opening from that machine's mirror.
     */
    private void deaconTasks() {
        List<PanelSync.Beads> all = sync.everywhere(SyncEngine.Priority.VISIBLE);
        if (all.get(0).loading()) { body.addView(new Skeleton(activity, chrome, 6, TASK_SHAPE)); return; }
        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < all.size(); i++) {
            PanelSync.Beads b = all.get(i);
            body.addView(heading(b.machine.isEmpty() ? machine : b.machine));
            if (b.loading()) { body.addView(new Skeleton(activity, chrome, 2, TASK_SHAPE)); continue; }
            if (b.error != null) body.addView(warn("Can't read its beads now: " + b.error + (b.mirror.isEmpty() ? "" : " · showing the last read")));
            else if (b.atMs > 0 && nowMs - b.atMs > BEADS_AGE_SHOWN_MS) body.addView(dim("beads from " + BeadCache.age(b.atMs, nowMs)));
            Map<String, BeadsModel.Store> machineStores = b.stores();
            // Only the machine on screen has live members to show on a bead.
            List<? extends FleetTree.Member> who = i == 0 ? members : java.util.Collections.<FleetTree.Member>emptyList();
            int shown = 0;
            for (Map.Entry<String, BeadsModel.ProjectBeads> p : BeadsModel.projectBeads(machineStores).entrySet()) {
                List<BeadsModel.Bead> beads = p.getValue().beads;
                int live = 0, working = 0;
                for (BeadsModel.Bead bead : beads) {
                    if (!BeadsModel.isClosed(bead)) live++;
                    if ("in_progress".equals(bead.status)) working++;
                }
                if (live == 0 && p.getValue().error == null) continue;
                shown++;
                String scope = b.machine + "\n" + p.getKey();
                boolean unfolded = deaconProjects.contains(scope);
                body.addView(projectRow(p.getKey(), live + " open" + (working > 0 ? " · " + working + " in progress" : ""), unfolded, scope));
                if (!unfolded) continue;
                if (p.getValue().error != null) body.addView(warn(p.getValue().error));
                String project = p.getKey();
                Where at = new Where(project, deaconOpen.computeIfAbsent(scope, k -> new HashSet<>()),
                        deaconFolded.computeIfAbsent(scope, k -> new HashSet<>()), who,
                        id -> b.bead(storeIn(project, id, machineStores), id),
                        id -> scope + "\n" + id, false);
                for (PanelModel.Row r : PanelModel.rows(BeadsModel.beadTree(beads), at.folded, at.open)) {
                    PanelModel.Row deeper = new PanelModel.Row(r.node, r.depth + 1, r.epic, r.folded, r.open, r.progress, r.closedAfter);
                    body.addView(row(deeper, at));
                    if (r.open) body.addView(plan(deeper, at));
                }
            }
            if (shown == 0) body.addView(dim("No open beads on " + (b.machine.isEmpty() ? machine : b.machine) + "."));
        }
    }

    private static String storeIn(String project, String id, Map<String, BeadsModel.Store> stores) {
        String store = BeadsModel.storeOf(project, id, stores);
        return store == null ? project : store;
    }

    /** A project of the deacon's Tasks: its name and open work; a tap unfolds or folds its tree. */
    private View projectRow(String project, String progress, boolean unfolded, String scope) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(TASK_ROW_DP));
        row.setPadding(0, dp(TASK_PAD_DP), 0, dp(TASK_PAD_DP));
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView title = ActionSheet.label(activity, project, 14, chrome.onSurface);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        words.addView(title);
        TextView sub = dim(progress);
        sub.setPadding(0, 0, 0, 0);
        words.addView(sub);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        row.setBackground(ActionSheet.ripple(chrome));
        row.setContentDescription(project + ", " + progress + (unfolded ? ". Tap to fold it" : ". Tap to show its beads"));
        row.setOnClickListener(v -> {
            if (!deaconProjects.remove(scope)) deaconProjects.add(scope);
            redraw(true);
            main.post(tick);
        });
        return row;
    }

    private View workedOnBy(List<FleetTree.Member> on) {
        LinearLayout line = new LinearLayout(activity);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(dim("Worked on by"));
        for (FleetTree.Member m : on) {
            String name = AgentNames.unnamed(m) ? AgentNames.UNNAMED : FleetPanes.displayTitle(m);
            TextView who = ActionSheet.label(activity, name, 12, chrome.primary);
            who.setPadding(dp(8), 0, dp(8), 0);
            who.setMinHeight(dp(40));
            who.setGravity(Gravity.CENTER_VERTICAL);
            who.setBackground(ActionSheet.ripple(chrome));
            who.setContentDescription("Show " + name);
            who.setOnClickListener(v -> host.focus(m.id));
            line.addView(who);
        }
        return line;
    }

    /** "panel.bead demo-1.2 plan 4 ms after the tap (kept 3m)": the first draw of each part after an open. */
    private void logFirst(Set<String> logged, String id, String part, BeadCache.Entry kept) {
        Long at = openedAt.get(id);
        if (at == null || !logged.add(id)) return;
        long ms = SystemClock.elapsedRealtime() - at;
        long age = Math.max(0, System.currentTimeMillis() - kept.atMs) / 1000;
        android.util.Log.i("herdr-ops", "panel.bead " + id + " " + part + " " + ms + " ms after the tap ("
                + (age < 5 ? "read now" : "kept " + UsageModel.span(age)) + ")");
    }

    /** Markdown as one selectable text; Quote carries the source of the blocks selected, under {@code header}. */
    private View markdown(String src, String header) {
        Map<String, BeadsModel.ProjectBeads> byProject = BeadsModel.projectBeads(stores);
        Set<String> ids = new HashSet<>();
        for (BeadsModel.ProjectBeads p : byProject.values()) if (p.beads != null) for (BeadsModel.Bead b : p.beads) ids.add(b.id);
        MdText md = MdText.of(src, ids::contains);
        SelectableText view = new SelectableText(activity, host::note);
        view.setQuote((start, end) -> host.quote(header, DocModel.quoteBody(md.sourceOf(start, end))));
        view.setText(spans(md, hostId), TextView.BufferType.SPANNABLE);
        view.setTextColor(chrome.onSurface);
        view.setTextSize(BODY_SP);
        if (android.os.Build.VERSION.SDK_INT >= 28) view.setLineHeight(dp(LINE_DP));
        else view.setLineSpacing(0, 1.4f);
        view.setPadding(0, dp(2), 0, dp(4));
        return view;
    }

    /** {@code source}: the saved host the text came from, kept on its links (a switch never retargets them). */
    private CharSequence spans(MdText md, String source) {
        SpannableStringBuilder s = new SpannableStringBuilder(md.text());
        int dim = chrome.raised;
        for (MdText.Style st : md.styles) {
            if (st.end <= st.start && st.kind != MdText.Style.Kind.RULE) continue;
            int a = st.start, b = st.end, flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
            switch (st.kind) {
                case HEADING: {
                    int level = Integer.parseInt(st.value);
                    // 18sp and 16sp over the 14sp body; deeper headings at the body's size, bold.
                    s.setSpan(new RelativeSizeSpan(level == 1 ? 18f / BODY_SP : level == 2 ? 16f / BODY_SP : 1f), a, b, flags);
                    s.setSpan(new StyleSpan(Typeface.BOLD), a, b, flags);
                    break;
                }
                case BOLD: s.setSpan(new StyleSpan(Typeface.BOLD), a, b, flags); break;
                case EM: s.setSpan(new StyleSpan(Typeface.ITALIC), a, b, flags); break;
                case CODE:
                    s.setSpan(new TypefaceSpan("monospace"), a, b, flags);
                    s.setSpan(new BackgroundColorSpan(dim), a, b, flags);
                    break;
                case PRE:
                    s.setSpan(new TypefaceSpan("monospace"), a, b, flags);
                    s.setSpan(new RelativeSizeSpan(0.9f), a, b, flags);
                    break;
                case QUOTE: s.setSpan(new QuoteSpan(GpuiChrome.withAlpha(chrome.onSurfaceVariant, 0x88)), a, b, flags); break;
                case BULLET: {
                    // Wrapped lines hang at the item's text, just past its "• " or "1. ".
                    int first = dp(14 * Integer.parseInt(st.value));
                    String marker = md.text().substring(a, Math.min(b, md.text().indexOf(' ', a) + 1));
                    s.setSpan(new LeadingMarginSpan.Standard(first, first + Math.round(bodyPaint().measureText(marker))), a, b, flags);
                    break;
                }
                case RULE: s.setSpan(new ForegroundColorSpan(GpuiChrome.withAlpha(chrome.onSurfaceVariant, 0x88)), a, b, flags); break;
                default: s.setSpan(link(st, source), a, b, flags); break;
            }
        }
        // The blank line between blocks is a gap, not a full line.
        String t = md.text();
        // 20dp above a heading, 8dp between other blocks (the gap line is sized; review P1-4).
        Set<Integer> headings = new HashSet<>();
        for (MdText.Block b : md.blocks) if ("heading".equals(b.kind)) headings.add(b.start);
        for (int i = t.indexOf("\n\n"); i >= 0; i = t.indexOf("\n\n", i + 2)) {
            s.setSpan(new AbsoluteSizeSpan(dp(headings.contains(i + 2) ? 18 : 8)), i + 1, i + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return s;
    }

    private final MdText.Taps linkTaps = new MdText.Taps() {
        @Override public void bead(String id) { openBead(id); }

        @Override public void file(String hostId, String path) { host.openFile(hostId, path); }

        @Override public void web(String url) { host.openLink(url); }
    };

    private ClickableSpan link(MdText.Style st, String source) {
        return new ClickableSpan() {
            @Override public void onClick(View widget) {
                // The doc's (or bead's) own machine, as it was asked for, never the one on screen now.
                MdText.tap(st, source, linkTaps);
            }

            @Override public void updateDrawState(TextPaint paint) {
                paint.setColor(chrome.primary);
                paint.setUnderlineText(st.kind != MdText.Style.Kind.BEAD);
            }
        };
    }

    /** A bead named in a doc: shown in Tasks, its parents unfolded and its plan open. */
    private void openBead(String id) {
        if (agent == null || !agent.hasTasks()) return;
        scrollOf[tab.ordinal()] = scroll.getScrollY();
        tab = PanelModel.Tab.TASKS;
        Map<String, BeadsModel.ProjectBeads> byProject = BeadsModel.projectBeads(stores);
        BeadsModel.ProjectBeads mine = byProject.get(agent.project);
        if (mine != null && mine.beads != null) for (String p : PanelModel.parentsOf(BeadsModel.beadTree(mine.beads), id)) folded.remove(p);
        if (open.add(id)) opened(id);
        redraw(true);
        main.post(tick);
    }

    private void showAge(String text, boolean ok) {
        age.setText(text);
        age.setTextColor(ok ? chrome.onSurfaceVariant : chrome.warning);
        age.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private TextPaint bodyPaint() {
        TextPaint paint = new TextPaint();
        paint.setTextSize(BODY_SP * activity.getResources().getDisplayMetrics().scaledDensity);
        return paint;
    }

    private TextView heading(String text) {
        TextView view = ActionSheet.label(activity, text, 14, chrome.onSurface);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setPadding(0, dp(12), 0, dp(6));
        if (android.os.Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
        return view;
    }

    private TextView dim(String text) {
        TextView view = ActionSheet.label(activity, text, 12, chrome.onSurfaceVariant);
        view.setPadding(0, dp(2), 0, dp(2));
        return view;
    }

    private TextView warn(String text) {
        TextView view = dim(text);
        view.setTextColor(chrome.warning);
        return view;
    }

    private int dp(float value) {
        return ActionSheet.dp(activity, value);
    }
}
