package com.alpha269.hyperisland.xposed;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import com.alpha269.hyperisland.island.HyperIslandController;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * In-process LSPosed hooks for silent AI generation and live Antigravity StepPlan checklists.
 * Broadcasts compact state snapshots to HyperIslandController inside com.android.systemui.
 *
 * Hooked versions (from user-provided base APKs):
 * - com.google.android.apps.antigravity 2026.12.18.1048586977 (nzo StepPlan, pse Running, oat Thinking, krk finishedGeneratingAt)
 * - com.anthropic.claude 1.261221.19 (j52.n9 SSE state machine, AnswerSendingService)
 * - com.openai.chatgpt 1.2026.349 (ConversationStreamingService, WorkReasoningNotificationForegroundService)
 */
public final class HyperOsAiAppHooks {
    private static final String TAG = "HyperBarAI";
    private static final String SYSUI_PKG = "com.android.systemui";
    private static final long MIN_DELTA_BROADCAST_MS = 1800L;
    private static final long HEARTBEAT_MS = 15_000L;
    private static final long PAUSE_DEBOUNCE_MS = 150L;
    private static final int MAX_STEPS = 6;

    private static volatile String targetPackage;
    private static volatile Context appContext;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static int resumedCount;
    private static boolean activeState;
    private static String lastState = "";
    private static String lastTitle = "";
    private static String lastSubtitle = "";
    private static String[] lastSteps;
    private static int lastDone = -1;
    private static int lastTotal = -1;
    private static long lastActiveSendMs;
    private static boolean pendingFgFalse;

    private static final Runnable sendFgFalse = () -> {
        if (pendingFgFalse && resumedCount <= 0) {
            pendingFgFalse = false;
            sendFg(false);
        }
    };

    private static final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (!activeState) return;
            sendState(true, lastState, lastTitle, lastSubtitle, lastSteps, lastDone, lastTotal, true);
            MAIN.postDelayed(this, HEARTBEAT_MS);
        }
    };

    private HyperOsAiAppHooks() {}

    public static boolean supports(String pkg) {
        return "com.anthropic.claude".equals(pkg)
            || "com.openai.chatgpt".equals(pkg)
            || "com.google.android.apps.antigravity".equals(pkg);
    }

    public static void install(String pkg, ClassLoader loader) {
        if (!supports(pkg) || loader == null) return;
        targetPackage = pkg;
        installLifecycleHooks();
        if ("com.google.android.apps.antigravity".equals(pkg)) {
            installAntigravityHooks(loader);
        } else if ("com.anthropic.claude".equals(pkg)) {
            installClaudeHooks(loader);
        } else if ("com.openai.chatgpt".equals(pkg)) {
            installChatGptHooks(loader);
        }
    }

    private static Context context() {
        Context c = appContext;
        if (c != null) return c;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                appContext = ((Context) app).getApplicationContext();
                if (appContext == null) appContext = (Context) app;
                return appContext;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void installLifecycleHooks() {
        try {
            XposedBridge.hookAllMethods(Application.class, "onCreate", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (p.thisObject instanceof Context && appContext == null) {
                        appContext = ((Context) p.thisObject).getApplicationContext();
                        if (appContext == null) appContext = (Context) p.thisObject;
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Application hook failed", t);
        }
        try {
            XposedBridge.hookAllMethods(Activity.class, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (!(p.thisObject instanceof Activity)) return;
                    Activity a = (Activity) p.thisObject;
                    if (!targetPackage.equals(a.getPackageName())) return;
                    if (appContext == null) appContext = a.getApplicationContext();
                    MAIN.post(() -> {
                        pendingFgFalse = false;
                        MAIN.removeCallbacks(sendFgFalse);
                        if (resumedCount == 0) sendFg(true);
                        resumedCount++;
                    });
                }
            });
            XposedBridge.hookAllMethods(Activity.class, "onPause", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (!(p.thisObject instanceof Activity)) return;
                    Activity a = (Activity) p.thisObject;
                    if (!targetPackage.equals(a.getPackageName())) return;
                    MAIN.post(() -> {
                        resumedCount = Math.max(0, resumedCount - 1);
                        if (resumedCount == 0) {
                            pendingFgFalse = true;
                            MAIN.removeCallbacks(sendFgFalse);
                            MAIN.postDelayed(sendFgFalse, PAUSE_DEBOUNCE_MS);
                        }
                    });
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Activity lifecycle hooks failed", t);
        }
    }

    // ==================== ANTIGRAVITY (com.google.android.apps.antigravity) ====================
    private static void installAntigravityHooks(ClassLoader loader) {
        // 1. pse = Running(isThinking: Boolean)
        try {
            Class<?> running = Class.forName("pse", false, loader);
            XposedBridge.hookAllConstructors(running, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    boolean thinking = p.args != null && p.args.length > 0 && Boolean.TRUE.equals(p.args[0]);
                    sendState(true, thinking ? "Thinking" : "Running", "Antigravity",
                        thinking ? "Thinking…" : "Agent is running", lastSteps, lastDone, lastTotal, false);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Antigravity Running hook unavailable", t);
        }

        // 2. oat = Thinking(text: String)
        try {
            Class<?> thinking = Class.forName("oat", false, loader);
            XposedBridge.hookAllConstructors(thinking, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    String snippet = p.args != null && p.args.length > 0 && p.args[0] instanceof String
                        ? cleanLine((String) p.args[0], 96) : "Thinking…";
                    sendState(true, "Thinking", "Antigravity", snippet, lastSteps, lastDone, lastTotal, false);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Antigravity Thinking hook unavailable", t);
        }

        // 3. krk = turn metadata with finishedGeneratingAt (arg index 6)
        try {
            Class<?> turn = Class.forName("krk", false, loader);
            XposedBridge.hookAllConstructors(turn, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length >= 7 && p.args[6] != null) {
                        sendState(false, "Done", "Antigravity", "", null, -1, -1, true);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Antigravity turn-finish hook unavailable", t);
        }

        // 4. nzo = StepPlan(items: List<...>) parsed from update_steps
        try {
            Class<?> stepPlan = Class.forName("nzo", false, loader);
            XposedBridge.hookAllConstructors(stepPlan, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (p.thisObject != null) emitStepPlan(p.thisObject);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Antigravity StepPlan hook unavailable", t);
        }
    }

    private static void emitStepPlan(Object plan) {
        try {
            Object rawItems = readField(plan, "a");
            if (!(rawItems instanceof List)) return;
            List<?> items = (List<?>) rawItems;
            if (items.isEmpty()) return;

            List<String> formatted = new ArrayList<>();
            int done = 0;
            int total = items.size();
            String activeStep = null;

            for (Object entry : items) {
                if (entry == null) continue;
                int status = classifyStepObject(entry);
                if (status == 2) done++;
                String label = extractStepLabel(entry);
                if (label == null || label.isEmpty()) continue;
                if (status == 1 && activeStep == null) activeStep = label;
                if (formatted.size() < MAX_STEPS) {
                    String prefix = status == 2 ? "[x] "
                        : status == 1 ? "[/] "
                        : status == 3 ? "[!] "
                        : status == 4 ? "[-] "
                        : "[ ] ";
                    formatted.add(prefix + label);
                }
            }

            if (formatted.isEmpty()) return;
            String summary = readField(plan, "h") instanceof String ? cleanLine((String) readField(plan, "h"), 80) : null;
            String title = activeStep != null ? activeStep : (summary != null && !summary.isEmpty() ? summary : "Antigravity");
            String state = done >= total && total > 0 ? "Done" : done + "/" + total;
            String[] stepsArr = formatted.toArray(new String[0]);

            // If all steps are done, send one clear completion update? Keep active until turn finishes
            // unless clearly idle.
            sendState(done < total, state, title,
                activeStep != null ? activeStep : done + "/" + total + " steps",
                stepsArr, done, total, true);
        } catch (Throwable ignored) {}
    }

    private static int classifyStepObject(Object entry) {
        String dump = String.valueOf(entry).toUpperCase(Locale.ROOT);
        if (dump.contains("DONE") || dump.contains("COMPLETED") || dump.contains("SUCCESS")) return 2;
        if (dump.contains("FAILED") || dump.contains("ERROR")) return 3;
        if (dump.contains("SKIPPED") || dump.contains("CANCEL")) return 4;
        if (dump.contains("IN_PROGRESS") || dump.contains("RUNNING") || dump.contains("ACTIVE") || dump.contains("WORKING")) return 1;
        // Fallback: inspect boolean / enum fields directly
        for (Field f : entry.getClass().getDeclaredFields()) {
            try {
                f.setAccessible(true);
                Object v = f.get(entry);
                if (v instanceof Enum<?>) {
                    String n = ((Enum<?>) v).name().toUpperCase(Locale.ROOT);
                    if (n.contains("DONE") || n.contains("COMPLET")) return 2;
                    if (n.contains("FAIL") || n.contains("ERR")) return 3;
                    if (n.contains("SKIP") || n.contains("CANCEL")) return 4;
                    if (n.contains("PROG") || n.contains("RUN") || n.contains("ACT")) return 1;
                }
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    private static String extractStepLabel(Object entry) {
        String best = null;
        for (Field f : entry.getClass().getDeclaredFields()) {
            if (f.getType() != String.class) continue;
            try {
                f.setAccessible(true);
                Object v = f.get(entry);
                if (v instanceof String) {
                    String s = cleanLine((String) v, 80);
                    if (s.length() >= 3 && !isStatusWord(s)) {
                        if (best == null || s.length() > best.length()) best = s;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (best != null) return best;
        String fallback = cleanLine(String.valueOf(entry), 80);
        return fallback.isEmpty() ? null : fallback;
    }

    private static boolean isStatusWord(String s) {
        String u = s.toUpperCase(Locale.ROOT);
        return "PENDING".equals(u) || "DONE".equals(u) || "COMPLETED".equals(u)
            || "IN_PROGRESS".equals(u) || "RUNNING".equals(u) || "FAILED".equals(u) || "SKIPPED".equals(u);
    }

    // ==================== CLAUDE (com.anthropic.claude) ====================
    private static void installClaudeHooks(ClassLoader loader) {
        // 1. j52.n9 = SSE event state tracker (message_start, content_block_stop, message_stop)
        try {
            Class<?> tracker = Class.forName("j52.n9", false, loader);
            XposedBridge.hookAllMethods(tracker, "B", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args == null || p.args.length < 2 || !(p.args[1] instanceof String)) return;
                    String evt = (String) p.args[1];
                    if ("message_start".equals(evt)) {
                        sendState(true, "Generating", "Claude", "Generating response…", null, -1, -1, true);
                    } else if ("message_stop".equals(evt)) {
                        sendState(false, "Done", "Claude", "", null, -1, -1, true);
                    }
                }
            });
            XposedBridge.hookAllMethods(tracker, "D", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args == null || p.args.length == 0 || p.args[0] == null) return;
                    String raw = String.valueOf(p.args[0]);
                    if (raw.contains("thinking_delta")) {
                        sendState(true, "Thinking", "Claude", "Thinking…", null, -1, -1, false);
                    } else if (raw.contains("text_delta")) {
                        sendState(true, "Generating", "Claude", "Generating response…", null, -1, -1, false);
                    } else if (raw.contains("input_json_delta")) {
                        sendState(true, "Working", "Claude", "Using tool…", null, -1, -1, false);
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Claude SSE tracker hook unavailable", t);
        }

        // 2. AnswerSendingService (unobfuscated Claude Code remote work service)
        hookServiceLifecycle(loader, "com.anthropic.claude.code.remote.work.AnswerSendingService",
            "Claude", "Working", "Sending answer…", null);
    }

    // ==================== CHATGPT (com.openai.chatgpt) ====================
    private static void installChatGptHooks(ClassLoader loader) {
        // 1. ConversationStreamingService (unobfuscated)
        hookServiceLifecycle(loader, "com.openai.feature.conversations.impl.coordinator.ConversationStreamingService",
            "ChatGPT", "Generating", "Generating response…", null);

        // 2. WorkReasoningNotificationForegroundService (unobfuscated)
        hookServiceLifecycle(loader, "com.openai.feature.conversations.impl.notifications.WorkReasoningNotificationForegroundService",
            "ChatGPT", "Thinking", "Reasoning…", "com.openai.conversations.work_reasoning.STOP");
    }

    private static void hookServiceLifecycle(ClassLoader loader, String className,
            String title, String state, String subtitle, String stopAction) {
        try {
            Class<?> service = Class.forName(className, false, loader);
            XposedBridge.hookAllMethods(service, "onStartCommand", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (p.thisObject instanceof Context && appContext == null) {
                        appContext = ((Context) p.thisObject).getApplicationContext();
                    }
                    String action = null;
                    if (p.args != null && p.args.length > 0 && p.args[0] instanceof Intent) {
                        action = ((Intent) p.args[0]).getAction();
                    }
                    if (stopAction != null && stopAction.equals(action)) {
                        sendState(false, "Done", title, "", null, -1, -1, true);
                    } else {
                        sendState(true, state, title, subtitle, null, -1, -1, true);
                    }
                }
            });
            XposedBridge.hookAllMethods(service, "onDestroy", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    sendState(false, "Done", title, "", null, -1, -1, true);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "Service hook unavailable: " + className, t);
        }
    }

    // ==================== IPC SENDER ====================
    private static void sendFg(boolean fg) {
        Context c = context();
        if (c == null || targetPackage == null) return;
        try {
            Intent intent = new Intent(HyperIslandController.ACTION_AI_STATE)
                .setPackage(SYSUI_PKG)
                .putExtra("pkg", targetPackage)
                .putExtra("fg", fg);
            c.sendBroadcast(intent);
        } catch (Throwable ignored) {}
    }

    private static void sendState(boolean active, String state, String title, String subtitle,
            String[] steps, int done, int total, boolean force) {
        long now = SystemClock.uptimeMillis();
        boolean changed = active != activeState
            || !safeEq(state, lastState)
            || !safeEq(title, lastTitle)
            || done != lastDone
            || total != lastTotal
            || stepsChanged(steps, lastSteps);
        if (active && !force && !changed && now - lastActiveSendMs < MIN_DELTA_BROADCAST_MS) return;

        activeState = active;
        lastState = state == null ? "" : state;
        lastTitle = title == null ? "" : title;
        lastSubtitle = subtitle == null ? "" : subtitle;
        lastSteps = steps;
        lastDone = done;
        lastTotal = total;
        lastActiveSendMs = now;

        MAIN.removeCallbacks(heartbeat);
        if (active) MAIN.postDelayed(heartbeat, HEARTBEAT_MS);

        Context c = context();
        if (c == null || targetPackage == null) return;
        try {
            Intent intent = new Intent(HyperIslandController.ACTION_AI_STATE)
                .setPackage(SYSUI_PKG)
                .putExtra("pkg", targetPackage)
                .putExtra("active", active)
                .putExtra("state", lastState)
                .putExtra("title", lastTitle)
                .putExtra("subtitle", lastSubtitle)
                .putExtra("done", done)
                .putExtra("total", total);
            if (steps != null && steps.length > 0) {
                intent.putExtra("steps", steps);
            }
            c.sendBroadcast(intent);
        } catch (Throwable ignored) {}
    }

    private static boolean stepsChanged(String[] a, String[] b) {
        if (a == b) return false;
        if (a == null || b == null || a.length != b.length) return true;
        for (int i = 0; i < a.length; i++) if (!safeEq(a[i], b[i])) return true;
        return false;
    }

    private static boolean safeEq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String cleanLine(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() > max ? t.substring(0, max - 1) + "…" : t;
    }

    private static Object readField(Object obj, String name) {
        if (obj == null) return null;
        try {
            Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
