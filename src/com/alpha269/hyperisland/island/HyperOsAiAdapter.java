package com.alpha269.hyperisland.island;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps live/ongoing notifications from AI assistant and agent apps into HyperBar's
 * existing IslandItem AI fields (claude/assistantStyle/claudeState/claudeStages/claudeTasks).
 *
 * Uses Android's public notification contract (ProgressStyle, requestPromotedOngoing,
 * shortCriticalText, InboxStyle text lines, and progress extras) inside SystemUI so it
 * survives Play Store updates without fragile per-app obfuscated hooks.
 */
public final class HyperOsAiAdapter {
    public static final String PKG_CLAUDE = "com.anthropic.claude";
    public static final String PKG_CHATGPT = "com.openai.chatgpt";
    public static final String PKG_GEMINI = "com.google.android.apps.bard";
    public static final String PKG_GOOGLE_APP = "com.google.android.googlequicksearchbox";
    public static final String PKG_ANTIGRAVITY = "com.google.android.apps.antigravity";

    public static final int STYLE_NONE = 0;
    public static final int STYLE_CLAUDE = 1;
    public static final int STYLE_CHATGPT = 2;
    public static final int STYLE_GEMINI = 3;
    public static final int STYLE_ANTIGRAVITY = 4;

    private static final int MAX_STAGES = 6;
    private static final Pattern STEP_FRACTION = Pattern.compile("\\b(\\d{1,3})\\s*/\\s*(\\d{1,3})\\s*(?:steps?|tasks?)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBERED_LINE = Pattern.compile("^\\s*\\d+[.)]\\s+.+");

    private HyperOsAiAdapter() {}

    /** Returns assistantStyle (1..4) or STYLE_NONE if the notification is not from a supported AI app. */
    public static int resolveStyle(String pkg, StatusBarNotification sbn, Notification n, Bundle extras) {
        if (pkg == null) return STYLE_NONE;
        if (PKG_CLAUDE.equals(pkg)) return STYLE_CLAUDE;
        if (PKG_CHATGPT.equals(pkg)) return STYLE_CHATGPT;
        if (PKG_GEMINI.equals(pkg)) return STYLE_GEMINI;
        if (PKG_ANTIGRAVITY.equals(pkg)) return STYLE_ANTIGRAVITY;
        if (PKG_GOOGLE_APP.equals(pkg)) {
            // Gemini's runtime lives inside Google App (com.google.android.apps.bard is a shell launcher).
            // Only match clearly Gemini-scoped notifications so Search/Weather stay untouched.
            String tag = sbn == null || sbn.getTag() == null ? "" : sbn.getTag();
            String channel = n == null || n.getChannelId() == null ? "" : n.getChannelId();
            String title = safeString(extras == null ? null : extras.getCharSequence(Notification.EXTRA_TITLE));
            String combined = (tag + " " + channel + " " + title).toLowerCase(Locale.ROOT);
            if (combined.contains("gemini") || combined.contains("bard")) return STYLE_GEMINI;
        }
        return STYLE_NONE;
    }

    /** True when this notification represents an active AI response, reasoning, or agent task. */
    public static boolean isCandidate(StatusBarNotification sbn, Notification n, Bundle extras) {
        if (sbn == null || n == null) return false;
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return false;
        if (Notification.CATEGORY_CALL.equals(n.category)) return false;
        Bundle b = extras == null ? new Bundle() : extras;
        if (b.containsKey(Notification.EXTRA_MEDIA_SESSION)) return false;

        int style = resolveStyle(sbn.getPackageName(), sbn, n, b);
        if (style == STYLE_NONE) return false;

        if (b.getBoolean("android.requestPromotedOngoing", false)) return true;

        boolean ongoing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        int max = b.getInt(Notification.EXTRA_PROGRESS_MAX, 0);
        boolean indeterminate = b.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false);
        boolean hasProgressStyle = max > 0 || indeterminate
            || b.containsKey("android.progressSegments")
            || b.containsKey("android.progressPoints");

        String channel = safeString(n.getChannelId()).toLowerCase(Locale.ROOT);
        String tag = safeString(sbn.getTag()).toLowerCase(Locale.ROOT);
        String title = safeString(b.getCharSequence(Notification.EXTRA_TITLE)).toLowerCase(Locale.ROOT);
        String text = safeString(b.getCharSequence(Notification.EXTRA_TEXT)).toLowerCase(Locale.ROOT);
        String bigText = safeString(b.getCharSequence(Notification.EXTRA_BIG_TEXT)).toLowerCase(Locale.ROOT);
        String combined = channel + " " + tag + " " + title + " " + text + " " + bigText;

        boolean activeChannel = channel.contains("agent_updates")
            || channel.contains("antigravity_agent")
            || channel.contains("work_reasoning")
            || channel.contains("reasoning")
            || channel.contains("answer_sending")
            || channel.contains("code_background")
            || channel.contains("streaming")
            || channel.contains("live_update");

        boolean activeText = containsAny(combined,
            "generating", "thinking", "reasoning", "responding", "writing",
            "working", "searching", "researching", "running", "in progress",
            "step in progress", "steps in progress", "subagent", "needs approval",
            "waiting for the agent", "background task", "sending answer");

        boolean hasStepFraction = STEP_FRACTION.matcher(title + " " + text + " " + bigText).find();

        if (ongoing && (hasProgressStyle || activeChannel || activeText || hasStepFraction)) return true;
        if (style == STYLE_ANTIGRAVITY && (hasProgressStyle || hasStepFraction || activeChannel
            || containsAny(combined, "needs approval", "waiting for the agent", "subagent running",
                "in progress", "thinking", "running"))) {
            return true;
        }
        return false;
    }

    /** Enrich a parsed IslandItem with AI branding, compact status, progress, and checklist steps. */
    public static void apply(StatusBarNotification sbn, Notification n, Bundle extras, IslandItem item) {
        if (sbn == null || n == null || item == null) return;
        Bundle b = extras == null ? new Bundle() : extras;
        int style = resolveStyle(sbn.getPackageName(), sbn, n, b);
        if (style == STYLE_NONE) return;

        item.claude = true;
        item.assistantStyle = style;
        item.accent = accentColor(style);
        item.pillColor = 0xff000000;
        item.iconTint = 0xffffffff;
        item.trailingColor = item.accent;

        String appLabel = appLabel(style);
        String title = safeString(b.getCharSequence(Notification.EXTRA_TITLE)).trim();
        String text = safeString(b.getCharSequence(Notification.EXTRA_TEXT)).trim();
        String bigText = safeString(b.getCharSequence(Notification.EXTRA_BIG_TEXT)).trim();
        String critical = safeString(b.getCharSequence("android.shortCriticalText")).trim();
        String combined = (title + "\n" + text + "\n" + bigText).toLowerCase(Locale.ROOT);

        // Extract checklist / task step lines when supplied via InboxStyle or multi-line text.
        String[] stages = extractStages(b, bigText, text);
        item.claudeStages = stages;

        // Parse step progress fraction (e.g., "2/5 steps" from Antigravity or checklist counts).
        int doneSteps = -1;
        int totalSteps = -1;
        Matcher m = STEP_FRACTION.matcher(title + " " + text + " " + bigText);
        if (m.find()) {
            try {
                doneSteps = Integer.parseInt(m.group(1));
                totalSteps = Integer.parseInt(m.group(2));
            } catch (NumberFormatException ignored) {
                doneSteps = totalSteps = -1;
            }
        }
        if (totalSteps <= 0 && stages.length > 0) {
            int countedDone = 0;
            for (String line : stages) {
                if (stageStatus(line) == 2) countedDone++;
            }
            if (countedDone > 0 || stages.length >= 2) {
                doneSteps = countedDone;
                totalSteps = stages.length;
            }
        }
        if (totalSteps > 0) {
            item.claudeTasks = totalSteps;
            if (item.progress < 0 && doneSteps >= 0 && doneSteps <= totalSteps) {
                item.progress = doneSteps / (float) totalSteps;
            }
        }

        // Choose concise status label for compact pill and expanded overline.
        String state = resolveStateLabel(combined, doneSteps, totalSteps, critical);
        item.claudeState = state;
        item.claudeQuestion = !title.isEmpty() ? title : appLabel;
        if (item.title == null || item.title.length() == 0) item.title = appLabel;
        if (item.subtitle == null || item.subtitle.length() == 0) {
            item.subtitle = !text.isEmpty() ? text : state;
        }
        item.overline = totalSteps > 0 ? appLabel + " · " + doneSteps + "/" + totalSteps : appLabel;

        // Compact trailing text/ring priority:
        // 1) Explicit shortCriticalText or "done/total" fraction for agent steps
        // 2) Progress ring when progress >= 0
        // 3) Concise status text ("Thinking", "Approval", "Generating", etc.)
        if (!critical.isEmpty()) {
            item.trailingText = critical;
            item.trailing = IslandItem.Trailing.TEXT;
        } else if (totalSteps > 0 && doneSteps >= 0) {
            item.trailingText = doneSteps + "/" + totalSteps;
            item.trailing = IslandItem.Trailing.TEXT;
        } else if (item.progress >= 0) {
            item.trailing = IslandItem.Trailing.PROGRESS_RING;
        } else {
            item.trailingText = state;
            item.trailing = IslandItem.Trailing.CLAUDE;
        }
    }

    /**
     * Classifies a checklist line prefix:
     * 0 = pending, 1 = in progress, 2 = done/completed, 3 = failed, 4 = skipped.
     */
    public static int stageStatus(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        if (s.startsWith("[x]") || s.startsWith("[X]") || s.startsWith("- [x]") || s.startsWith("- [X]")
            || s.startsWith("✓") || s.startsWith("✔") || s.startsWith("☑") || s.startsWith("✅")
            || lower.contains("(done)") || lower.startsWith("done:")) {
            return 2;
        }
        if (s.startsWith("[!]") || s.startsWith("- [!]") || s.startsWith("✗") || s.startsWith("✘")
            || s.startsWith("✕") || s.startsWith("❌") || lower.contains("failed")) {
            return 3;
        }
        if (s.startsWith("[-]") || s.startsWith("- [-]") || s.startsWith("–") || lower.contains("skipped")) {
            return 4;
        }
        if (s.startsWith("[/]") || s.startsWith("[~]") || s.startsWith("- [/]") || s.startsWith("- [~]")
            || s.startsWith("→") || s.startsWith("▸") || s.startsWith("▶") || s.startsWith("●")
            || s.startsWith("⏳") || s.startsWith("🔄") || lower.contains("in progress") || lower.contains("running")) {
            return 1;
        }
        return 0;
    }

    /** Strips checklist prefix markers for clean display next to our vector/glyph status dot. */
    public static String cleanStageLabel(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        s = s.replaceFirst("^(?:[-*•]\\s+)?\\[[xX !/~\\-]\\]\\s*", "");
        s = s.replaceFirst("^[✓✔☑✅✗✘✕❌○◯●▸▶→⏳🔄–]\\s*", "");
        return s.trim();
    }

    public static boolean isGeminiAliasPackage(String pkg) {
        return PKG_GEMINI.equals(pkg) || PKG_GOOGLE_APP.equals(pkg);
    }

    public static String appLabel(int style) {
        switch (style) {
            case STYLE_CLAUDE: return "Claude";
            case STYLE_CHATGPT: return "ChatGPT";
            case STYLE_GEMINI: return "Gemini";
            case STYLE_ANTIGRAVITY: return "Antigravity";
            default: return "AI";
        }
    }

    public static int accentColor(int style) {
        switch (style) {
            case STYLE_CLAUDE: return 0xffd97757;
            case STYLE_CHATGPT: return 0xff10a37f;
            case STYLE_GEMINI: return 0xff6a9bff;
            case STYLE_ANTIGRAVITY: return 0xff4788ff;
            default: return 0xffffffff;
        }
    }

    private static String resolveStateLabel(String combined, int doneSteps, int totalSteps, String critical) {
        if (combined.contains("needs approval") || combined.contains("waiting for the agent")) return "Approval";
        if (combined.contains("failed")) return "Failed";
        if (combined.contains("thinking") || combined.contains("reasoning")) return "Thinking";
        if (combined.contains("research")) return "Research";
        if (combined.contains("search")) return "Searching";
        if (combined.contains("running") || combined.contains("in progress")) return "Running";
        if (totalSteps > 0 && doneSteps >= 0) return doneSteps + "/" + totalSteps;
        if (!critical.isEmpty()) return critical;
        if (combined.contains("generating") || combined.contains("responding") || combined.contains("writing")) return "Generating";
        return "Working";
    }

    private static String[] extractStages(Bundle b, String bigText, String text) {
        List<String> lines = new ArrayList<>();
        CharSequence[] inbox = b.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (inbox != null && inbox.length > 0) {
            for (CharSequence cs : inbox) {
                String line = safeString(cs).trim();
                if (!line.isEmpty()) lines.add(line);
                if (lines.size() >= MAX_STAGES) break;
            }
            return lines.toArray(new String[0]);
        }
        String source = !bigText.isEmpty() ? bigText : text;
        if (source.indexOf('\n') < 0) return new String[0];
        String[] split = source.split("\\r?\\n");
        int checklistHits = 0;
        List<String> candidates = new ArrayList<>();
        for (String raw : split) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (isChecklistLine(line)) checklistHits++;
            candidates.add(line);
        }
        if (checklistHits == 0 && candidates.size() < 2) return new String[0];
        for (String line : candidates) {
            if (checklistHits > 0 && !isChecklistLine(line) && line.length() > 64) continue;
            lines.add(line);
            if (lines.size() >= MAX_STAGES) break;
        }
        return lines.toArray(new String[0]);
    }

    private static boolean isChecklistLine(String line) {
        if (line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ")
            || line.startsWith("[") || line.startsWith("✓") || line.startsWith("✔")
            || line.startsWith("○") || line.startsWith("●") || line.startsWith("☑")
            || line.startsWith("✅") || line.startsWith("❌") || line.startsWith("✗")
            || line.startsWith("✕") || line.startsWith("→") || line.startsWith("▸")
            || line.startsWith("▶") || line.startsWith("⏳") || line.startsWith("🔄")
            || line.startsWith("–")) {
            return true;
        }
        return NUMBERED_LINE.matcher(line).matches();
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) return true;
        }
        return false;
    }

    private static String safeString(CharSequence value) {
        return value == null ? "" : value.toString();
    }
}
