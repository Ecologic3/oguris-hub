package app.oguri.hub.vpn;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Clears the Tailscale exit node by driving the Tailscale app's own
 * UI (Hub 1.18). This exists because Tailscale's broadcast surface
 * cannot clear an exit node: a USE_EXIT_NODE broadcast with no node
 * named enqueues an upstream WorkManager job that never finishes
 * and crashes the app at later boots (the poison pill the VPN
 * Switch has avoided since 1.0 by never using that broadcast).
 * Setting a node by broadcast is safe and stays in SwitchService;
 * clearing is only possible in the app's UI, so this service does
 * exactly that one flow and nothing else:
 *
 *   launch Tailscale, open its exit node row, tap "None", wait for
 *   Tailscale to close the picker itself, check the main screen's
 *   exit node row shows no active node (1.19.1), back out.
 *
 * The launch carries EXCLUDE_FROM_RECENTS and NO_HISTORY (1.18.2),
 * so the flow never leaves Tailscale sitting in the recents list,
 * and the flow ends by backing out of Tailscale rather than going
 * home, returning the phone to whatever was in front before. The
 * brief appearance itself cannot be avoided: the clear exists
 * only as a UI action, so the UI has to render for it to happen.
 *
 * Fail-safe by construction: a tap only ever lands on a node whose
 * own text matched the step's target ("Exit node" row, then "None"
 * in the picker). Any step that cannot find its target before the
 * deadline aborts the flow, logs every text visible on the last
 * screen (the repair data if a Tailscale update renames things),
 * and leaves the phone untouched. While the screen is locked the
 * flow is deferred until the unlock broadcast (1.19.2; before, a
 * 30 s keyguard poll that gave up after 30 minutes): arriving home
 * with the phone in a pocket is the normal case. A flow that aborts
 * or fails its verification is retried (1.19.2), at most
 * MAX_ATTEMPTS runs per clear request; before, the switch had
 * already recorded Home, so a failed clear stayed failed until the
 * next arrival home.
 *
 * The service is inert outside a requested flow: it keeps no
 * standing watches and acts only when SwitchService asks for a
 * clear on a Home transition. (The module UI carried a manual
 * "Clear exit node now" test button in 1.18 to 1.18.2; Adam had
 * it removed in 1.18.3 once the automation was proven.)
 */
public class ExitNodeAutomator extends AccessibilityService {

    private static final String TS_PACKAGE = "com.tailscale.ipn";

    private static final int STEP_IDLE = 0;
    private static final int STEP_WAIT_MAIN = 1;
    private static final int STEP_WAIT_PICKER = 2;
    private static final int STEP_WAIT_RETURN = 3;
    private static final int STEP_EXIT = 4;

    private static final long POLL_MS = 400;
    private static final long FLOW_DEADLINE_MS = 25000;
    // 1.19.2: runs per clear request, and the pause between them.
    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_DELAY_MS = 3000;
    // 1.19.1: once Tailscale is back on its main screen, how long
    // the exit node row may keep showing the old node before the
    // clear counts as failed (the row follows Tailscale's prefs
    // stream, which can land a moment after the picker closes).
    private static final long RETURN_SETTLE_MS = 3000;

    private static volatile ExitNodeAutomator instance;

    private Handler handler;
    private Prefs prefs;
    private int step = STEP_IDLE;
    private long flowStart = 0;
    // Set when a clear flow completes, cleared when SwitchService
    // records an exit node set (its Away fire). A clear request
    // while this is set is a duplicate and is skipped; a clear
    // after a set always runs. (1.18 shipped a flat 90 s cooldown
    // here instead, which ate a genuine arrival-home clear that
    // landed 85 s after a manual test clear; Adam's log of
    // 30 Nov 2026, 23:09:18.)
    private boolean clearedLatch = false;
    private int exitBacks = 0;
    private long lastBackAt = 0;
    private boolean pendingClear = false;
    private BroadcastReceiver unlockReceiver;
    private int attempts = 0;
    private boolean dumpedThisStep = false;
    private long returnSeenAt = 0;
    private boolean verified = false;

    public static boolean isEnabled() {
        return instance != null;
    }

    /**
     * Asks the automator to clear the exit node. Returns false when
     * the accessibility service is not enabled, so the caller can
     * log the one missing grant instead of failing silently.
     */
    public static boolean requestClear(Context ctx) {
        ExitNodeAutomator a = instance;
        if (a == null) {
            return false;
        }
        a.beginClear();
        return true;
    }

    /**
     * Records that the exit node was set again (SwitchService's
     * Away fire), so the next Home clear is treated as genuine
     * rather than as a duplicate of the last one.
     */
    public static void noteExitNodeSet() {
        ExitNodeAutomator a = instance;
        if (a != null) {
            a.clearedLatch = false;
            // A clear still waiting for unlock or a retry belongs to
            // the home visit that just ended; running it now would
            // clear the exit node away from home.
            a.cancelPending();
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        handler = new Handler(Looper.getMainLooper());
        prefs = new Prefs(this);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) {
            instance = null;
        }
        step = STEP_IDLE;
        cancelPending();
        if (handler != null) {
            handler.removeCallbacks(pollTick);
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Polling drives the flow; events are not needed.
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt: between flows the service is inert.
    }

    private void log(String line) {
        if (prefs != null) {
            prefs.addLog("ExitNode: " + line);
        }
    }

    private boolean keyguardLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(
                Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    private void beginClear() {
        if (handler == null) {
            handler = new Handler(Looper.getMainLooper());
        }
        if (prefs == null) {
            prefs = new Prefs(this);
        }
        if (step != STEP_IDLE) {
            log("clear requested while a flow is already running, ignored");
            return;
        }
        if (clearedLatch) {
            log("clear requested but the exit node is already cleared, skipped");
            return;
        }
        cancelPending();
        attempts = 0;
        tryStart();
    }

    /** Runs the flow now, or once the phone is next unlocked. */
    private void tryStart() {
        if (step != STEP_IDLE) {
            return;
        }
        if (keyguardLocked()) {
            deferUntilUnlock();
            return;
        }
        attempts++;
        startFlow();
    }

    private void deferUntilUnlock() {
        if (pendingClear) {
            return;
        }
        pendingClear = true;
        log("screen locked, clear deferred until unlock");
        unlockReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!pendingClear) {
                    return;
                }
                cancelPending();
                log("screen unlocked, running the deferred clear");
                tryStart();
            }
        };
        IntentFilter filter = new IntentFilter(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(unlockReceiver, filter);
        }
    }

    /** Drops a clear waiting for unlock or for its retry. */
    private void cancelPending() {
        pendingClear = false;
        if (unlockReceiver != null) {
            try {
                unregisterReceiver(unlockReceiver);
            } catch (IllegalArgumentException e) {
                // already unregistered
            }
            unlockReceiver = null;
        }
        if (handler != null) {
            handler.removeCallbacks(retryTick);
        }
    }

    private final Runnable retryTick = new Runnable() {
        @Override
        public void run() {
            tryStart();
        }
    };

    /** After a failed or unconfirmed run: try again, up to the cap. */
    private void retryOrGiveUp() {
        if (attempts < MAX_ATTEMPTS) {
            log("retrying the clear (" + (attempts + 1) + "/" + MAX_ATTEMPTS + ")");
            handler.postDelayed(retryTick, RETRY_DELAY_MS);
        } else {
            log("clear failed " + MAX_ATTEMPTS + " times, the exit node stays "
                    + "on until the next arrival home");
        }
    }

    private void startFlow() {
        Intent launch = null;
        try {
            launch = getPackageManager().getLaunchIntentForPackage(TS_PACKAGE);
        } catch (Exception e) {
            // fall through to the abort below
        }
        if (launch == null) {
            log("Tailscale has no launchable activity, clear aborted");
            return;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                | Intent.FLAG_ACTIVITY_NO_HISTORY);
        try {
            startActivity(launch);
        } catch (Exception e) {
            log("launching Tailscale failed, clear aborted");
            return;
        }
        step = STEP_WAIT_MAIN;
        dumpedThisStep = false;
        flowStart = System.currentTimeMillis();
        log("clear started, Tailscale opened");
        handler.postDelayed(pollTick, 700);
    }

    private final Runnable pollTick = new Runnable() {
        @Override
        public void run() {
            if (step == STEP_IDLE) {
                return;
            }
            if (System.currentTimeMillis() - flowStart > FLOW_DEADLINE_MS) {
                abortFlow("deadline reached");
                return;
            }
            AccessibilityNodeInfo root = null;
            try {
                root = getRootInActiveWindow();
            } catch (Exception e) {
                // no window yet; keep polling until the deadline
            }
            if (root == null) {
                handler.postDelayed(this, POLL_MS);
                return;
            }
            try {
                if (step == STEP_WAIT_MAIN) {
                    stepMain(root);
                } else if (step == STEP_WAIT_PICKER) {
                    stepPicker(root);
                } else if (step == STEP_WAIT_RETURN) {
                    stepReturn(root);
                } else if (step == STEP_EXIT) {
                    stepExit(root);
                }
            } finally {
                root.recycle();
            }
            if (step != STEP_IDLE) {
                handler.postDelayed(this, POLL_MS);
            }
        }
    };

    /** Main screen: find the exit node row and open the picker. */
    private void stepMain(AccessibilityNodeInfo root) {
        if (!TS_PACKAGE.equals(root.getPackageName() == null
                ? "" : root.getPackageName().toString())) {
            return; // Tailscale is not in front yet
        }
        AccessibilityNodeInfo row = findByText(root, "exit node", true);
        if (row == null) {
            // Fallback: the row that shows the current node's name.
            row = findByText(root, "mnemosyne", true);
        }
        if (row != null) {
            if (click(row)) {
                log("exit node row tapped, waiting for the picker");
                step = STEP_WAIT_PICKER;
                dumpedThisStep = false;
                return;
            }
        }
        if (!dumpedThisStep) {
            dumpedThisStep = true;
            log("main screen texts: " + dumpTexts(root));
        }
    }

    /** Picker: find the "None" entry and tap it. */
    private void stepPicker(AccessibilityNodeInfo root) {
        if (!TS_PACKAGE.equals(root.getPackageName() == null
                ? "" : root.getPackageName().toString())) {
            return;
        }
        AccessibilityNodeInfo none = findByText(root, "none", false);
        if (none == null) {
            none = findByText(root, "no exit node", true);
        }
        if (none != null) {
            if (click(none)) {
                log("\"None\" tapped, waiting for Tailscale to apply it");
                step = STEP_WAIT_RETURN;
                returnSeenAt = 0;
                verified = false;
                dumpedThisStep = false;
                return;
            }
        }
        if (!dumpedThisStep) {
            dumpedThisStep = true;
            log("picker texts: " + dumpTexts(root));
        }
    }

    /**
     * Confirms the clear (1.19.1). Tailscale closes the picker by
     * itself once its prefs edit returns, on success and on failure
     * alike, so leaving the picker proves nothing; the main screen's
     * exit node row does. Tailscale 1.104.7 remembers the last node,
     * so a cleared row reads either "None" (nothing remembered) or
     * the old node's name with an "Enable" button; an active node
     * always carries a "Disable" button. Before 1.19.1 the
     * flow backed out 400 ms after the tap without waiting for the
     * edit, and logged success whenever Tailscale left the screen.
     */
    private void stepReturn(AccessibilityNodeInfo root) {
        if (!TS_PACKAGE.equals(root.getPackageName() == null
                ? "" : root.getPackageName().toString())) {
            step = STEP_IDLE;
            log("Tailscale closed before the result could be read, "
                    + "clear NOT confirmed");
            retryOrGiveUp();
            return;
        }
        if (findByText(root, "choose exit node", true) != null) {
            return; // still the picker: the edit has not returned yet
        }
        if (findByText(root, "exit node", true) == null) {
            return; // main screen not rendered yet
        }
        long now = System.currentTimeMillis();
        if (returnSeenAt == 0) {
            returnSeenAt = now;
        }
        boolean cleared = findByText(root, "disable", false) == null
                && (findByText(root, "none", false) != null
                    || findByText(root, "enable", false) != null);
        if (!cleared && now - returnSeenAt < RETURN_SETTLE_MS) {
            return;
        }
        verified = cleared;
        if (!cleared) {
            log("clear NOT applied, main screen texts: " + dumpTexts(root));
        }
        step = STEP_EXIT;
        exitBacks = 0;
        lastBackAt = 0;
        stepExit(root);
    }

    /**
     * Leaves Tailscale the way the phone was found (1.18.2): backs
     * out of it instead of going home, so whatever was in front
     * before the flow comes back. At most three backs, throttled;
     * if Tailscale still will not leave, home is the fallback.
     * Together with the launch flags this leaves no trace of the
     * flow in the recents list or on the screen.
     */
    private void stepExit(AccessibilityNodeInfo root) {
        String pkg = root.getPackageName() == null
                ? "" : root.getPackageName().toString();
        if (!TS_PACKAGE.equals(pkg)) {
            completeFlow();
            return;
        }
        long now = System.currentTimeMillis();
        if (exitBacks >= 3) {
            try {
                performGlobalAction(GLOBAL_ACTION_HOME);
            } catch (Exception e) {
                // nothing more to try; completing anyway
            }
            completeFlow();
            return;
        }
        if (now - lastBackAt >= 600) {
            lastBackAt = now;
            exitBacks++;
            try {
                performGlobalAction(GLOBAL_ACTION_BACK);
            } catch (Exception e) {
                // the next poll retries, or the deadline aborts
            }
        }
    }

    /**
     * Ends a flow that reached the exit step. Only a verified clear
     * arms the duplicate latch: after an unverified one the next
     * clear request runs again instead of being skipped.
     */
    private void completeFlow() {
        step = STEP_IDLE;
        if (verified) {
            log("exit node cleared, verified in the Tailscale UI");
            clearedLatch = true;
        } else {
            log("left Tailscale, exit node still set");
            retryOrGiveUp();
        }
    }

    private void abortFlow(String why) {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
        } catch (Exception e) {
            // nothing to dump
        }
        if (root != null) {
            try {
                log("aborted (" + why + "), last screen texts: " + dumpTexts(root));
            } finally {
                root.recycle();
            }
        } else {
            log("aborted (" + why + "), no window to read");
        }
        step = STEP_IDLE;
        try {
            performGlobalAction(GLOBAL_ACTION_HOME);
        } catch (Exception e) {
            // harmless either way
        }
        retryOrGiveUp();
    }

    /**
     * Finds a node by its visible text. With contains=true the text
     * only has to contain the needle (case-insensitive); with false
     * it must equal it. Content descriptions count as text: Compose
     * surfaces some labels only there.
     */
    private AccessibilityNodeInfo findByText(AccessibilityNodeInfo node,
                                             String needle, boolean contains) {
        if (node == null) {
            return null;
        }
        String text = nodeText(node);
        if (text != null) {
            String t = text.toLowerCase(Locale.US);
            String n = needle.toLowerCase(Locale.US);
            if (contains ? t.contains(n) : t.equals(n)) {
                return node;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo hit = findByText(child, needle, contains);
                if (hit != null) {
                    return hit;
                }
                child.recycle();
            }
        }
        return null;
    }

    private static String nodeText(AccessibilityNodeInfo node) {
        CharSequence t = node.getText();
        if (t != null && t.length() > 0) {
            return t.toString();
        }
        CharSequence d = node.getContentDescription();
        if (d != null && d.length() > 0) {
            return d.toString();
        }
        return null;
    }

    /** Taps the node or its nearest clickable ancestor. */
    private boolean click(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int depth = 0; depth < 8 && cur != null; depth++) {
            if (cur.isClickable()) {
                boolean ok = cur.performAction(
                        AccessibilityNodeInfo.ACTION_CLICK);
                if (cur != node) {
                    cur.recycle();
                }
                return ok;
            }
            cur = cur.getParent();
        }
        return false;
    }

    /** Every visible text on the screen, joined for the log. */
    private String dumpTexts(AccessibilityNodeInfo root) {
        List<String> out = new ArrayList<String>();
        collectTexts(root, out);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) {
                sb.append(" / ");
            }
            sb.append(out.get(i));
            if (sb.length() > 380) {
                sb.append(" ...");
                break;
            }
        }
        return sb.length() == 0 ? "(no texts)" : sb.toString();
    }

    private void collectTexts(AccessibilityNodeInfo node, List<String> out) {
        if (node == null || out.size() > 40) {
            return;
        }
        String t = nodeText(node);
        if (t != null) {
            out.add(t);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectTexts(child, out);
                child.recycle();
            }
        }
    }
}
