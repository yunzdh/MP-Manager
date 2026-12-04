package io.github.abdurazaaqmohammed.feature.files;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;

import io.github.abdurazaaqmohammed.MPManager.R;
import io.github.abdurazaaqmohammed.privilege.api.PrivilegeManager;
import io.github.abdurazaaqmohammed.privilege.api.ShellSession;
import io.github.abdurazaaqmohammed.util.misc.AppExecutors;
import io.github.abdurazaaqmohammed.util.text.ShellQuote;

/**
 * MT 管理器风格的脚本执行窗口：黑底等宽字体、实时输出、底部「复制 / 停止(关闭)」，
 * 结束后追加彩色退出码行。
 */
public final class ScriptRunDialog {
    private static final int COLOR_BAR = 0xFF1F1F1F;
    private static final int COLOR_BG = 0xFF000000;
    private static final int COLOR_TEXT = 0xFFE6E6E6;
    private static final int COLOR_PROMPT = 0xFF4CAF50;
    private static final int COLOR_ERROR = 0xFFFF5252;
    private static final int COLOR_KEY = 0xFF2B2B2B;
    /** 输出缓冲上限，防止长时间运行的脚本撑爆内存。 */
    private static final int MAX_CHARS = 400_000;

    private final Context context;
    private final File script;
    private final boolean asRoot;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private Dialog dialog;
    private TextView outputTv;
    private ScrollView scroll;
    private TextView stopBtn;
    private final StringBuilder buffer = new StringBuilder();
    private volatile Process process;
    private volatile boolean finished = false;
    private volatile boolean userStopped = false;
    private boolean stickToBottom = true;
    private boolean renderScheduled = false;

    public ScriptRunDialog(Context context, File script, boolean asRoot) {
        this.context = context;
        this.script = script;
        this.asRoot = asRoot;
    }

    public void show() {
        buildUi();
        dialog.show();
        Window w = dialog.getWindow();
        if (w != null) {
            int sw = context.getResources().getDisplayMetrics().widthPixels;
            int sh = context.getResources().getDisplayMetrics().heightPixels;
            w.setLayout((int) (sw * 0.94f), (int) (sh * 0.72f));
        }
        append((asRoot ? "# " : "$ ") + "sh " + script.getAbsolutePath() + "\n", COLOR_PROMPT, true);
        AppExecutors.io().execute(asRoot ? this::runRoot : this::runLocal);
    }

    // ------------------------------------------------------------------ UI

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                context.getResources().getDisplayMetrics()));
    }

    private void buildUi() {
        dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnCancelListener(d -> stopProcess());
        dialog.setOnDismissListener(d -> stopProcess());

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_BG);
        bg.setCornerRadius(dp(14));
        root.setBackground(bg);
        root.setClipToOutline(true);

        // 标题栏
        TextView title = new TextView(context);
        title.setText(script.getName());
        title.setTextColor(COLOR_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(dp(16), 0, dp(16), 0);
        title.setBackgroundColor(COLOR_BAR);
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

        // 输出区
        outputTv = new TextView(context);
        outputTv.setTextColor(COLOR_TEXT);
        outputTv.setTypeface(Typeface.MONOSPACE);
        outputTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        outputTv.setTextIsSelectable(true);
        outputTv.setPadding(dp(10), dp(8), dp(10), dp(8));
        scroll = new ScrollView(context);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.addView(outputTv, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.getViewTreeObserver().addOnScrollChangedListener(() -> {
            View child = scroll.getChildAt(0);
            if (child == null) return;
            int diff = child.getBottom() - (scroll.getHeight() + scroll.getScrollY());
            stickToBottom = diff < dp(40);
        });
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部按钮栏
        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(COLOR_BAR);
        bar.setPadding(dp(10), dp(8), dp(10), dp(8));

        TextView copyBtn = button(context.getString(R.string.copy_all), false);
        copyBtn.setOnClickListener(v -> copyOutput());
        bar.addView(copyBtn, btnLp());

        stopBtn = button(context.getString(R.string.stop), true);
        stopBtn.setOnClickListener(v -> {
            if (finished) {
                dialog.dismiss();
            } else if (process != null) {
                userStopped = true;
                stopProcess();
            }
        });
        // Root 执行是一次性阻塞调用，无法中途停止
        if (asRoot) setEnabledLook(stopBtn, false);
        bar.addView(stopBtn, btnLp());

        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
    }

    private LinearLayout.LayoutParams btnLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        return lp;
    }

    private TextView button(String text, boolean primary) {
        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(primary ? 0xFF000000 : COLOR_TEXT);
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(8));
        d.setColor(primary ? COLOR_PROMPT : COLOR_KEY);
        tv.setBackground(d);
        tv.setClickable(true);
        return tv;
    }

    private void setEnabledLook(TextView tv, boolean enabled) {
        tv.setEnabled(enabled);
        tv.setAlpha(enabled ? 1f : 0.4f);
    }

    // ------------------------------------------------------------- output

    private final SpannableStringBuilder spannable = new SpannableStringBuilder();

    private void append(String text, int color, boolean bold) {
        ui.post(() -> {
            int start = spannable.length();
            spannable.append(text);
            int end = spannable.length();
            if (color != COLOR_TEXT) {
                spannable.setSpan(new ForegroundColorSpan(color), start, end,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (bold) {
                spannable.setSpan(new StyleSpan(Typeface.BOLD), start, end,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            buffer.append(text);
            if (spannable.length() > MAX_CHARS) {
                int cut = spannable.length() - MAX_CHARS / 2;
                spannable.delete(0, cut);
                buffer.delete(0, Math.min(cut, buffer.length()));
            }
            scheduleRender();
        });
    }

    /** 合并高频输出，约每 50ms 刷新一次界面。 */
    private void scheduleRender() {
        if (renderScheduled) return;
        renderScheduled = true;
        ui.postDelayed(() -> {
            renderScheduled = false;
            outputTv.setText(spannable);
            if (stickToBottom) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        }, 50);
    }

    private void copyOutput() {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("script output", buffer.toString()));
            Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show();
        }
    }

    // ----------------------------------------------------------- running

    private void runLocal() {
        int exit = -1;
        try {
            ProcessBuilder pb = new ProcessBuilder("sh", script.getAbsolutePath());
            File parent = script.getParentFile();
            if (parent != null && parent.isDirectory()) pb.directory(parent);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            process = p;
            try {
                p.getOutputStream().close(); // 非交互脚本遇到 EOF，不会卡在 read
            } catch (Exception ignored) {
            }
            try (InputStream is = p.getInputStream();
                 Reader r = new InputStreamReader(is)) {
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) != -1) {
                    append(new String(buf, 0, n), COLOR_TEXT, false);
                }
            }
            exit = p.waitFor();
        } catch (Exception e) {
            if (!userStopped) {
                append("\n" + e.getMessage() + "\n", COLOR_ERROR, false);
            }
        }
        finish(exit);
    }

    private void runRoot() {
        int exit = -1;
        try {
            ShellSession.ShellResult r = PrivilegeManager.Root.execute(context,
                    "sh " + ShellQuote.escapeShellArg(script.getAbsolutePath()) + " </dev/null", 120);
            exit = r.exitCode();
            String out = r.output();
            String err = r.error();
            if (out != null && !out.isEmpty()) append(out.endsWith("\n") ? out : out + "\n", COLOR_TEXT, false);
            if (err != null && !err.isEmpty()) append(err.endsWith("\n") ? err : err + "\n", COLOR_ERROR, false);
        } catch (Exception e) {
            append("\n" + e.getMessage() + "\n", COLOR_ERROR, false);
        }
        finish(exit);
    }

    private void finish(int exit) {
        finished = true;
        final boolean ok = exit == 0;
        final String line = userStopped
                ? context.getString(R.string.sh_process_stopped)
                : context.getString(R.string.sh_process_finished, exit);
        final int color = (ok && !userStopped) ? COLOR_PROMPT : COLOR_ERROR;
        append("\n" + line + "\n", color, true);
        ui.post(() -> {
            stopBtn.setText(R.string.close);
            setEnabledLook(stopBtn, true);
        });
    }

    private void stopProcess() {
        Process p = process;
        if (p != null && !finished) {
            try {
                p.destroyForcibly();
            } catch (Exception ignored) {
            }
        }
    }
}
