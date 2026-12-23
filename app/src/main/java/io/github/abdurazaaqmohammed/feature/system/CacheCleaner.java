package io.github.abdurazaaqmohammed.feature.system;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class CacheCleaner {
    public static class QueueItem {
        public final String packageName;
        public final String label;

        public QueueItem(String packageName, String label) {
            this.packageName = packageName;
            this.label = label == null ? packageName : label;
        }
    }

    public interface Listener {
        void onAppStarted(String label, int index, int total);

        void onAppCleared(String packageName);

        void onAppSkipped(String packageName);

        void onFinished(int cleared, int total);
    }

    private static final String[] STORAGE_WORDS = new String[]{
            "storage", "almacenamiento", "stockage", "speicher", "armazenamento",
            "archiviazione", "spazio", "хранилище", "память", "depolama", "saklama",
            "kullanım", "تخزين", "مساحة", "存储", "儲存", "저장", "ストレージ", "ที่เก็บ", "penyimpanan"
    };
    private static final String[] CLEAR_WORDS = new String[]{
            "clear", "borrar", "vaciar", "vider", "effacer", "supprimer", "leeren",
            "löschen", "limpar", "apagar", "cancella", "svuota", "elimina",
            "очистить", "стереть", "temizle", "sil", "مسح", "清除", "清理",
            "지우기", "삭제", "消去", "クリア", "ล้าง", "xóa", "hapus"
    };
    private static final String[] CACHE_WORDS = new String[]{
            "cach", "кеш", "кэш", "önbellek", "缓存", "快取", "캐시", "キャッシュ", "แคช", "đệm"
    };
    private static final String[] KEEP_WORDS = new String[]{
            "stor", "data", "datos", "données", "donnee", "daten", "dados", "dati",
            "данн", "veril", "datum", "dữ liệu", "数据", "資料", "데이터", "データ", "ข้อมูล"
    };

    // Confirmation-dialog buttons, matched exactly (trimmed, lower-cased)
    // so descriptive text is never clicked.
    private static final String[] CONFIRM_WORDS = new String[]{
            "ok", "确定", "確認", "确认", "yes", "是", "clear", "清除", "清理",
            "delete", "删除", "확인", "aceptar", "accepter",
            "bestätigen", "confirmar", "conferma", "подтвердить", "onayla"
    };
    private static final String[] CANCEL_WORDS = new String[]{
            "cancel", "取消", "취소", "cancelar", "annuler", "abbrechen",
            "annulla", "отмена", "iptal", "キャンセル"
    };

    // Dialog text that means clear-data / erase, never clear-cache:
    // a dialog mentioning these must never be confirmed by us.
    private static final String[] DANGER_PHRASES = new String[]{
            "clear storage", "clear data", "erase data", "factory reset",
            "清除数据", "清除存储", "删除数据", "清除所有数据", "恢复出厂"
    };

    // Exact Settings / app-manager packages (AOSP + known OEM variants).
    // No substring matching: "com.evil.settings" must not pass. The
    // package that actually handles ACTION_APPLICATION_DETAILS_SETTINGS
    // on this device is resolved at runtime and trusted in addition.
    private static final String[] SETTINGS_PACKAGES = new String[]{
            "com.android.settings",
            "com.miui.securitycenter",
            "com.coloros.safecenter",
            "com.vivo.permissionmanager",
            "com.huawei.systemmanager",
            "com.hihonor.systemmanager",
            "com.transsion.phonemanager"
    };
    private static volatile String resolvedSettingsPackage;

    private static final Object LOCK = new Object();
    private static List<QueueItem> queue;
    private static int position;
    private static int cleared;
    private static int state;
    private static long deadline;
    private static long lastAction;
    private static boolean confirmClicked;
    private static boolean targetPageVerified;
    private static Listener listener;
    private static Context appContext;
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final Runnable watchdog = CacheCleaner::onWatchdog;

    private static final int STATE_FIND = 0;
    private static final int STATE_AFTER_CLEAR = 1;
    private static final int STATE_BACKING_OUT = 2;
    private static final long APP_TIMEOUT = 25000L;
    private static final long ACTION_COOLDOWN = 700L;

    public static boolean isServiceEnabled(Context context) {
        try {
            String flat = new ComponentName(context.getPackageName(), CacheCleanerService.class.getName()).flattenToString();
            String active = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(active)) return false;
            for (String part : active.split(":")) {
                if (flat.equalsIgnoreCase(part.trim())) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public static void openAccessibilitySettings(Context context) {
        try {
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    public static boolean isRunning() {
        synchronized (LOCK) {
            return queue != null;
        }
    }

    public static boolean start(Context context, List<QueueItem> items, Listener callback) {
        synchronized (LOCK) {
            if (queue != null) return false;
            if (items == null || items.isEmpty()) return false;
            if (!isServiceEnabled(context)) return false;
            queue = new ArrayList<>(items);
            position = -1;
            cleared = 0;
            listener = callback;
            appContext = context.getApplicationContext();
        }
        handler.post(watchdog);
        nextApp();
        return true;
    }

    public static void stop() {
        Listener done;
        int c;
        int t;
        synchronized (LOCK) {
            done = listener;
            c = cleared;
            t = queue == null ? 0 : queue.size();
            queue = null;
            listener = null;
        }
        handler.removeCallbacks(watchdog);
        if (done != null) done.onFinished(c, t);
    }

    public static void stopQuiet() {
        synchronized (LOCK) {
            queue = null;
            listener = null;
        }
        handler.removeCallbacks(watchdog);
    }

    static void onEvent(AccessibilityService service, AccessibilityEvent event) {
        List<QueueItem> q;
        synchronized (LOCK) {
            q = queue;
        }
        if (q == null || service == null) return;
        try {
            CharSequence pkg = event == null ? null : event.getPackageName();
            if (pkg != null && appContext != null && pkg.toString().equals(appContext.getPackageName())) return;
        } catch (Exception ignored) {
        }
        int type = event == null ? -1 : event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return;
        drive(service);
    }

    private static void onWatchdog() {
        List<QueueItem> q;
        synchronized (LOCK) {
            q = queue;
        }
        if (q == null) return;
        long now = System.currentTimeMillis();
        boolean expired;
        synchronized (LOCK) {
            expired = now > deadline;
        }
        if (expired) {
            skipCurrent("timeout");
            return;
        }
        handler.removeCallbacks(watchdog);
        handler.postDelayed(watchdog, 1000);
    }

    private static void nextApp() {
        QueueItem item;
        int total;
        synchronized (LOCK) {
            if (queue == null) return;
            position++;
            if (position >= queue.size()) {
                List<QueueItem> q = queue;
                queue = null;
                Listener done = listener;
                listener = null;
                int c = cleared;
                handler.removeCallbacks(watchdog);
                if (done != null) done.onFinished(c, q.size());
                return;
            }
            item = queue.get(position);
            total = queue.size();
            state = STATE_FIND;
            confirmClicked = false;
            targetPageVerified = false;
            deadline = System.currentTimeMillis() + APP_TIMEOUT;
            lastAction = 0;
        }
        final QueueItem current = item;
        final int index = position;
        Listener cb;
        synchronized (LOCK) {
            cb = listener;
        }
        if (cb != null) cb.onAppStarted(current.label, index, total);
        handler.removeCallbacks(watchdog);
        handler.postDelayed(watchdog, 1000);
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + current.packageName));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(intent);
        } catch (Exception e) {
            skipCurrent("open failed");
        }
    }

    private static void skipCurrent(String reason) {
        QueueItem item;
        synchronized (LOCK) {
            if (queue == null || state == STATE_BACKING_OUT) return;
            item = position >= 0 && position < queue.size() ? queue.get(position) : null;
        }
        Listener cb;
        synchronized (LOCK) {
            cb = listener;
        }
        if (cb != null && item != null) cb.onAppSkipped(item.packageName);
        backOutThenNext();
    }

    private static void drive(AccessibilityService service) {
        int st;
        synchronized (LOCK) {
            if (queue == null) return;
            st = state;
        }
        if (st == STATE_BACKING_OUT) return;
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            if (now - lastAction < ACTION_COOLDOWN) return;
        }
        AccessibilityNodeInfo root;
        try {
            root = service.getRootInActiveWindow();
        } catch (Exception e) {
            return;
        }
        if (root == null) return;
        try {
            // Never click outside the Settings app: the app-details page
            // we opened lives there, so any other foreground window (a
            // chat app with a "clear cache" button, an overlay, ...) is
            // not ours to touch.
            if (!isSettingsWindow(root)) return;
            if (st == STATE_AFTER_CLEAR) {
                verifyCleared(root);
                return;
            }
            if (st == STATE_FIND) {
                // Before the first click for this app, the page must
                // actually show the target app (label or package name).
                // The storage sub-page may not repeat the label, so this
                // is checked once on the details page we opened.
                boolean verified;
                QueueItem targetItem;
                synchronized (LOCK) {
                    verified = targetPageVerified;
                    targetItem = queue != null && position >= 0 && position < queue.size()
                            ? queue.get(position) : null;
                }
                if (!verified) {
                    if (targetItem == null || !pageShowsTarget(root, targetItem)) return;
                    synchronized (LOCK) {
                        targetPageVerified = true;
                    }
                }
                AccessibilityNodeInfo clear = findClearCache(root);
                if (clear != null && clickNode(clear)) {
                    synchronized (LOCK) {
                        lastAction = System.currentTimeMillis();
                        state = STATE_AFTER_CLEAR;
                        confirmClicked = false;
                        deadline = lastAction + 8000;
                    }
                    // Poll for the confirmation dialog / disabled button;
                    // counting happens only after verification.
                    handler.postDelayed(CacheCleaner::pollVerify, 700);
                    return;
                }
                AccessibilityNodeInfo storage = findStorage(root);
                if (storage != null && clickNode(storage)) {
                    synchronized (LOCK) {
                        lastAction = System.currentTimeMillis();
                        deadline = lastAction + APP_TIMEOUT;
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            try {
                root.recycle();
            } catch (Exception ignored) {
            }
        }
    }


    /**
     * True only for the exact system Settings / app-manager package.
     * Substring matching is spoofable (any app can name itself
     * com.evil.settings), so only an allowlist of known packages plus
     * the package this device resolves for the app-details intent
     * counts. Unknown OEMs fail safe: we never click, the app times
     * out and is skipped.
     */
    private static boolean isSettingsWindow(AccessibilityNodeInfo root) {
        try {
            CharSequence pkg = root.getPackageName();
            if (pkg == null) return false;
            String p = pkg.toString();
            if (appContext != null && p.equals(appContext.getPackageName())) return false;
            for (String known : SETTINGS_PACKAGES) {
                if (p.equals(known)) return true;
            }
            String resolved = resolvedSettingsPackage;
            if (resolved == null && appContext != null) {
                try {
                    Intent probe = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:com.android.settings"));
                    android.content.pm.ResolveInfo info = appContext.getPackageManager()
                            .resolveActivity(probe, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
                    if (info != null && info.activityInfo != null) {
                        resolved = info.activityInfo.packageName;
                        resolvedSettingsPackage = resolved;
                    }
                } catch (Exception ignored) {
                }
            }
            return p.equals(resolved);
        } catch (Exception ignored) {
        }
        return false;
    }

    /** True if the page text shows the target app label or package. */
    private static boolean pageShowsTarget(AccessibilityNodeInfo root, QueueItem item) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collectTextNodes(root, all);
        String label = item.label == null ? "" : item.label.trim();
        for (AccessibilityNodeInfo node : all) {
            String text = nodeText(node).trim();
            if (text.isEmpty()) continue;
            if (!label.isEmpty() && text.equals(label)) return true;
            if (text.equals(item.packageName)) return true;
        }
        // Label may be part of a longer title line; accept containment
        // only for reasonably specific labels.
        if (label.length() >= 3) {
            for (AccessibilityNodeInfo node : all) {
                if (nodeText(node).contains(label)) return true;
            }
        }
        return false;
    }

    private static void pollVerify() {
        synchronized (LOCK) {
            if (queue == null || state != STATE_AFTER_CLEAR) return;
        }
        AccessibilityService svc = activeService;
        if (svc == null) return;
        AccessibilityNodeInfo root = null;
        try {
            root = svc.getRootInActiveWindow();
            if (root != null && isSettingsWindow(root)) verifyCleared(root);
        } catch (Exception ignored) {
        } finally {
            if (root != null) {
                try {
                    root.recycle();
                } catch (Exception ignored) {
                }
            }
        }
        synchronized (LOCK) {
            if (queue == null || state != STATE_AFTER_CLEAR) return;
            if (System.currentTimeMillis() > deadline) {
                // Not verified in time: report skipped, never cleared.
                handler.post(() -> skipCurrent("clear not verified"));
                return;
            }
        }
        handler.postDelayed(CacheCleaner::pollVerify, 700);
    }

    /**
     * After clicking "clear cache": handle a confirmation dialog if one
     * appears, and count the app as cleared only once the clear-cache
     * button is disabled/gone (cache actually emptied) or the dialog's
     * positive button was clicked and the dialog dismissed.
     */
    private static void verifyCleared(AccessibilityNodeInfo root) {
        boolean alreadyConfirmed;
        synchronized (LOCK) {
            alreadyConfirmed = confirmClicked;
        }
        if (!alreadyConfirmed) {
            AccessibilityNodeInfo confirm = findConfirmButton(root);
            if (confirm != null) {
                if (clickNode(confirm)) {
                    synchronized (LOCK) {
                        confirmClicked = true;
                        lastAction = System.currentTimeMillis();
                        deadline = lastAction + 8000;
                    }
                }
                return;
            }
        }
        AccessibilityNodeInfo clear = findClearCacheNode(root);
        boolean emptied = clear == null || !isEnabledSafe(clear);
        if (emptied && (alreadyConfirmed || clear != null)) {
            // Button present-but-disabled proves the cache is empty.
            // Button gone counts only after we confirmed a dialog,
            // otherwise we may simply have navigated away.
            QueueItem item;
            Listener cb;
            synchronized (LOCK) {
                if (queue == null || state != STATE_AFTER_CLEAR) return;
                item = position >= 0 && position < queue.size() ? queue.get(position) : null;
                cb = listener;
                cleared++;
                state = STATE_BACKING_OUT;
            }
            if (cb != null && item != null) cb.onAppCleared(item.packageName);
            backOutThenNext();
        }
    }

    private static boolean isEnabledSafe(AccessibilityNodeInfo node) {
        try {
            return node.isEnabled();
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Positive button of the clear-cache confirmation dialog, or null.
     * Safety requirements, all mandatory:
     * - confirm and cancel buttons share a common ancestor within a
     *   few levels (same dialog subtree, typically the same button bar);
     * - that subtree's text mentions cache, so an unrelated permission
     *   or other dialog in the same window is never confirmed;
     * - the subtree does not mention clear-data/erase phrases.
     */
    private static AccessibilityNodeInfo findConfirmButton(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collectTextNodes(root, all);
        List<AccessibilityNodeInfo> confirms = new ArrayList<>();
        List<AccessibilityNodeInfo> cancels = new ArrayList<>();
        for (AccessibilityNodeInfo node : all) {
            String text = nodeText(node).trim().toLowerCase(Locale.ROOT);
            if (text.isEmpty()) continue;
            boolean isCancel = containsExact(text, CANCEL_WORDS);
            boolean isConfirm = !isCancel && containsExact(text, CONFIRM_WORDS)
                    && !containsAny(text, KEEP_WORDS);
            if (!isCancel && !isConfirm) continue;
            AccessibilityNodeInfo clickable = clickableAncestor(node);
            if (clickable == null || !isEnabledSafe(clickable)) continue;
            (isCancel ? cancels : confirms).add(clickable);
        }
        for (AccessibilityNodeInfo confirm : confirms) {
            for (AccessibilityNodeInfo cancel : cancels) {
                AccessibilityNodeInfo dialog = commonAncestor(confirm, cancel, 4);
                if (dialog == null) continue;
                StringBuilder sb = new StringBuilder();
                collectSubtreeText(dialog, sb, new int[]{0});
                String dialogText = sb.toString().toLowerCase(Locale.ROOT);
                if (!containsAny(dialogText, CACHE_WORDS)) continue;
                if (containsAny(dialogText, DANGER_PHRASES)) continue;
                return confirm;
            }
        }
        return null;
    }

    /** Nearest common ancestor within maxDepth steps of both nodes. */
    private static AccessibilityNodeInfo commonAncestor(AccessibilityNodeInfo a,
                                                        AccessibilityNodeInfo b, int maxDepth) {
        List<AccessibilityNodeInfo> chainA = ancestorChain(a, maxDepth);
        AccessibilityNodeInfo current = b;
        for (int i = 0; i <= maxDepth && current != null; i++) {
            for (AccessibilityNodeInfo candidate : chainA) {
                if (candidate.equals(current)) return current;
            }
            try {
                current = current.getParent();
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static List<AccessibilityNodeInfo> ancestorChain(AccessibilityNodeInfo node, int maxDepth) {
        List<AccessibilityNodeInfo> chain = new ArrayList<>();
        AccessibilityNodeInfo current = node;
        for (int i = 0; i <= maxDepth && current != null; i++) {
            chain.add(current);
            try {
                current = current.getParent();
            } catch (Exception e) {
                break;
            }
        }
        return chain;
    }

    private static void collectSubtreeText(AccessibilityNodeInfo node, StringBuilder sb, int[] count) {
        if (node == null || count[0] > 200) return;
        count[0]++;
        try {
            String t = nodeText(node);
            if (!t.isEmpty()) sb.append(t).append('\n');
            int kids = node.getChildCount();
            for (int i = 0; i < kids; i++) {
                AccessibilityNodeInfo kid = null;
                try {
                    kid = node.getChild(i);
                } catch (Exception ignored) {
                }
                if (kid != null) collectSubtreeText(kid, sb, count);
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean containsExact(String text, String[] words) {
        for (String w : words) {
            if (text.equals(w)) return true;
        }
        return false;
    }

    private static void backOutThenNext() {
        synchronized (LOCK) {
            if (queue == null) return;
            state = STATE_BACKING_OUT;
        }
        handler.postDelayed(() -> {
            synchronized (LOCK) {
                if (queue == null) return;
            }
            performBack();
            handler.postDelayed(() -> {
                synchronized (LOCK) {
                    if (queue == null) return;
                }
                performBack();
                handler.postDelayed(CacheCleaner::nextApp, 900);
            }, 700);
        }, 400);
    }

    private static void performBack() {
        try {
            AccessibilityService svc = activeService;
            if (svc != null) svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
        } catch (Exception ignored) {
        }
    }

    private static volatile AccessibilityService activeService;

    static void setActiveService(AccessibilityService service) {
        activeService = service;
    }

    private static AccessibilityNodeInfo findStorage(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collectTextNodes(root, all);
        for (AccessibilityNodeInfo node : all) {
            String text = nodeText(node).toLowerCase(Locale.ROOT);
            if (text.isEmpty()) continue;
            if (containsAny(text, CLEAR_WORDS) && containsAny(text, CACHE_WORDS)) continue;
            if (!containsAny(text, STORAGE_WORDS)) continue;
            AccessibilityNodeInfo clickable = clickableAncestor(node);
            if (clickable != null) return clickable;
        }
        return null;
    }

    private static AccessibilityNodeInfo findClearCache(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo clickable = findClearCacheNode(root);
        if (clickable == null || !isEnabledSafe(clickable)) return null;
        return clickable;
    }

    /** Clear-cache button regardless of enabled state (for verification). */
    private static AccessibilityNodeInfo findClearCacheNode(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collectTextNodes(root, all);
        for (AccessibilityNodeInfo node : all) {
            String text = nodeText(node).toLowerCase(Locale.ROOT);
            if (text.isEmpty()) continue;
            if (!containsAny(text, CLEAR_WORDS)) continue;
            if (!containsAny(text, CACHE_WORDS)) continue;
            if (containsAny(text, KEEP_WORDS)) continue;
            AccessibilityNodeInfo clickable = clickableAncestor(node);
            if (clickable == null) continue;
            return clickable;
        }
        return null;
    }

    private static void collectTextNodes(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out) {
        if (node == null) return;
        try {
            CharSequence t = node.getText();
            if (t != null && t.length() > 0) out.add(node);
            int kids = node.getChildCount();
            for (int i = 0; i < kids; i++) {
                AccessibilityNodeInfo kid = null;
                try {
                    kid = node.getChild(i);
                } catch (Exception ignored) {
                }
                if (kid != null) collectTextNodes(kid, out);
            }
        } catch (Exception ignored) {
        }
    }

    private static String nodeText(AccessibilityNodeInfo node) {
        try {
            CharSequence t = node.getText();
            if (t != null && t.length() > 0) return t.toString();
            CharSequence d = node.getContentDescription();
            if (d != null && d.length() > 0) return d.toString();
        } catch (Exception ignored) {
        }
        return "";
    }

    private static AccessibilityNodeInfo clickableAncestor(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        while (current != null) {
            try {
                if (current.isClickable()) return current;
            } catch (Exception e) {
                return null;
            }
            AccessibilityNodeInfo parent;
            try {
                parent = current.getParent();
            } catch (Exception e) {
                return null;
            }
            if (parent == null) return null;
            if (current != node) {
                try {
                    current.recycle();
                } catch (Exception ignored) {
                }
            }
            current = parent;
        }
        return null;
    }

    private static boolean clickNode(AccessibilityNodeInfo node) {
        try {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean containsAny(String text, String[] words) {
        for (String w : words) {
            if (text.contains(w)) return true;
        }
        return false;
    }
}
