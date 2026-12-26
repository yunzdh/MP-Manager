package io.github.abdurazaaqmohammed.feature.files;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.abdurazaaqmohammed.MPManager.R;
import io.github.abdurazaaqmohammed.util.misc.AppExecutors;
import io.github.abdurazaaqmohammed.util.misc.MpTestLog;

/**
 * Loki 风格的全屏终端执行页：黑底等宽字体实时输出、自动滚动，
 * 底部终端键盘栏（Esc/Tab/Ctrl/Alt/方向键等）+ 软键盘输入，
 * 输入经 ScriptExecEngine.Running.writeInput 写入进程 stdin。
 */
public final class ScriptRunDialog {
    private static final int COLOR_BAR = 0xFF1F1F1F;
    private static final int COLOR_BG = 0xFF000000;
    private static final int COLOR_TEXT = 0xFFE6E6E6;
    private static final int COLOR_PROMPT = 0xFF4CAF50;
    private static final int COLOR_ERROR = 0xFFFF5252;
    private static final int COLOR_NOTICE = 0xFFFFC107;
    private static final int COLOR_KEY = 0xFF2B2B2B;
    private static final int COLOR_KEY_ON = 0xFF4CAF50;
    /** 输出缓冲上限，防止长时间运行的脚本撑爆内存。 */
    private static final int MAX_CHARS = 400_000;
    /** 选择复制快照上限：只取尾部，避免大输出一次性排版卡死。 */
    private static final int SELECT_SNAPSHOT_MAX = 100_000;

    private final Context context;
    private final File script;
    /** 可读副本，仅用于嗅探 ELF 文件头（原路径可能 root-only 应用读不了）。 */
    private final File probeFile;
    private final ScriptExecOptions options;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 当前终端实例（最小化后靠它恢复，输出在后台继续累积）。 */
    private static ScriptRunDialog activeInstance;
    private View floatingEntry;
    private Dialog dialog;
    private TextView outputTv;
    private ScrollView scroll;
    private TextView stopBtn;
    private EditText hiddenInput;
    private TextView ctrlKey;
    private TextView altKey;
    private final StringBuilder buffer = new StringBuilder();
    private volatile ScriptExecEngine.Running running;
    /** 启动句柄：ROOT 探测期间 running 还没赋值，停止靠它取消。 */
    private volatile ScriptExecEngine.Running pendingHandle;
    // 输出合并队列：读线程只入队，主线程单消费者限量排空，
    // yes 类洪泛不会把主线程队列淹没；超限丢最旧块并提示。
    private static final int PENDING_MAX_CHARS = 256_000;
    private static final int DRAIN_BUDGET_CHARS = 32_000;
    private final ArrayDeque<Object[]> pendingOutput = new ArrayDeque<>();
    private int pendingChars = 0;
    private boolean drainScheduled = false;
    private boolean droppedNoticeShown = false;
    private volatile boolean finished = false;
    private volatile boolean userStopped = false;
    /** 后台继续：关闭页面但不杀进程。 */
    private volatile boolean keepRunningInBackground = false;
    private boolean stickToBottom = true;
    private boolean renderScheduled = false;
    private boolean ctrlSticky = false;
    private volatile boolean imeVisible = false;
    private boolean altSticky = false;
    /** 管道无 tty 回显，输入需本地回显；伪终端由 tty 回显。 */
    private volatile boolean echoInput;
    /** 实际使用的通道（回退后可能与所选不同）。 */
    private volatile ScriptExecOptions.Mode activeMode;
    /** 管道模式行缓冲：普通字符先本地累积回显，回车才整行发送。 */
    private final StringBuilder lineBuffer = new StringBuilder();
    /** 已回显但未提交的字符数，退格只擦自己回显的。 */
    private int echoedPending = 0;
    /** 输入单线程顺序写入，粘贴多行/特殊键不乱序。 */
    private final ExecutorService inputExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mp-term-input");
        t.setDaemon(true);
        return t;
    });

    public ScriptRunDialog(Context context, File script, ScriptExecOptions options) {
        this(context, script, options, script);
    }

    public ScriptRunDialog(Context context, File script, ScriptExecOptions options,
                           File probeFile) {
        this.context = context;
        this.script = script;
        this.probeFile = probeFile;
        this.options = options;
        this.activeMode = options.mode;
        this.echoInput = options.mode != ScriptExecOptions.Mode.PTY;
    }

    public void show() {
        activeInstance = this;
        buildUi();
        dialog.show();
        Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        String modeLabel = options.mode == ScriptExecOptions.Mode.PTY
                ? context.getString(R.string.sh_mode_pty)
                : context.getString(R.string.sh_mode_native_su);
        ScriptExecEngine.ExecType type = ScriptExecEngine.detectExecType(
                probeFile != null && probeFile.canRead() ? probeFile : script);
        append("🚀 开始执行脚本：" + script.getAbsolutePath() + "\n",
                COLOR_PROMPT, true);
        if (type == ScriptExecEngine.ExecType.ELF) {
            append(script.getName() + "[Loki] exec type: direct ./ (ELF) ✅\n",
                    COLOR_PROMPT, false);
        } else {
            append(script.getName() + "[Loki] exec type: sh ✅\n", COLOR_PROMPT, false);
        }
        append("[模式：" + modeLabel + (options.useRoot ? " · ROOT" : " · 普通") + "]\n",
                COLOR_NOTICE, false);
        ui.postDelayed(cursorBlink, 530);
        // 打开终端就弹软键盘，脚本等输入时不用再点屏幕
        ui.postDelayed(this::focusSoftKeyboard, 350);
        AppExecutors.io().execute(this::runScript);
    }

    // ------------------------------------------------------------------ UI

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                context.getResources().getDisplayMetrics()));
    }

    private void buildUi() {
        dialog = new Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                onBack();
                return true;
            }
            return false;
        });
        dialog.setOnDismissListener(d -> {
            if (!keepRunningInBackground) stopProcess();
        });

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);

        // 标题栏：脚本名 + 路径 + 复制/停止
        LinearLayout titleBar = new LinearLayout(context);
        titleBar.setOrientation(LinearLayout.HORIZONTAL);
        titleBar.setGravity(Gravity.CENTER_VERTICAL);
        titleBar.setBackgroundColor(COLOR_BAR);
        titleBar.setPadding(dp(14), dp(6), dp(8), dp(6));

        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(context);
        title.setText(script.getName());
        title.setTextColor(COLOR_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        titleCol.addView(title);
        TextView path = new TextView(context);
        path.setText(script.getAbsolutePath());
        path.setTextColor(0xFF9E9E9E);
        path.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        path.setSingleLine(true);
        titleCol.addView(path);
        titleBar.addView(titleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));


        TextView keyboardBtn = barButton("\u2328");
        keyboardBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        keyboardBtn.setOnClickListener(v -> {
            if (imeVisible) {
                hideSoftKeyboard();
            } else {
                focusSoftKeyboard();
            }
        });
        titleBar.addView(keyboardBtn);

        // 标题栏右上角红色方形停止按钮
        stopBtn = barButton("\u25a0");
        stopBtn.setTextColor(0xFFFFFFFF);
        stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        GradientDrawable stopBg = new GradientDrawable();
        stopBg.setCornerRadius(dp(6));
        stopBg.setColor(0xFFE53935);
        stopBtn.setBackground(stopBg);
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        stopLp.setMargins(dp(6), 0, 0, 0);
        stopBtn.setLayoutParams(stopLp);
        stopBtn.setOnClickListener(v -> {
            if (finished) {
                dialog.dismiss();
            } else {
                userStopped = true;
                stopProcess();
            }
        });
        titleBar.addView(stopBtn);

        TextView menuBtn = barButton("\u22ee");
        menuBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        menuBtn.setOnClickListener(this::showOverflowMenu);
        titleBar.addView(menuBtn);
        root.addView(titleBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 输出区
        outputTv = new TextView(context);
        outputTv.setTextColor(COLOR_TEXT);
        outputTv.setTypeface(Typeface.MONOSPACE);
        outputTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        // 不能 selectable：可选文本会吞掉点击，软键盘永远弹不出来
        outputTv.setTextIsSelectable(false);
        outputTv.setFocusable(false);
        outputTv.setClickable(false);
        outputTv.setLongClickable(false);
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
        // 轻点输出区弹软键盘，长按输出区打开选择复制。
        // 以前按下就弹，平板上滑动/收键盘时一碰屏幕键盘又被顶回来，
        // 看起来像关不掉，所以只认轻点。
        final boolean[] longPressed = {false};
        android.view.GestureDetector tapDetector = new android.view.GestureDetector(context,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapUp(android.view.MotionEvent e) {
                        if (longPressed[0]) return false; // 长按后松手不弹键盘
                        focusSoftKeyboard();
                        return false;
                    }

                    @Override
                    public void onLongPress(android.view.MotionEvent e) {
                        longPressed[0] = true;
                        scroll.performHapticFeedback(
                                android.view.HapticFeedbackConstants.LONG_PRESS);
                        openSelectCopy();
                    }
                });
        scroll.setOnTouchListener((v, event) -> {
            if (event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                longPressed[0] = false;
            }
            tapDetector.onTouchEvent(event);
            return false; // 不消费，保留滚动
        });
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 隐藏输入框：承接软键盘，逐字转发到进程 stdin。
        // 用自定义 InputConnection 直接拦截 commitText/delete/sendKeyEvent，
        // 不走 Editable/TextWatcher，避免中文输入法 composing 文本被提前/重复发送。
        hiddenInput = new TerminalInput(context);
        hiddenInput.setTextSize(1);
        hiddenInput.setTextColor(Color.TRANSPARENT);
        hiddenInput.setBackgroundColor(Color.TRANSPARENT);
        hiddenInput.setCursorVisible(false);
        hiddenInput.setSingleLine(true);
        hiddenInput.setFocusable(true);
        hiddenInput.setFocusableInTouchMode(true);
        hiddenInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        hiddenInput.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_ACTION_NONE);
        root.addView(hiddenInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // 终端键盘栏
        root.addView(keyRow(new String[]{"Esc", "Tab", "PgUp", "Home", "End", "PgDn"}));
        root.addView(keyRow(new String[]{"Ctrl", "Alt", "←", "↓", "↑", "→", "⏎"}));

        // 软键盘不挡底部：全屏 Dialog 的 adjustResize 常不生效，改用
        // IME insets 给根布局加底部 padding——输出区（weight）随之收缩，
        // 终端键盘栏被顶到软键盘上方，最新输出自动滚到键盘上方可见。
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int imeBottom;
            int navBottom;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
                navBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            } else {
                imeBottom = insets.getSystemWindowInsetBottom();
                navBottom = 0;
            }
            boolean wasVisible = imeVisible;
            imeVisible = imeBottom > 0;
            if (wasVisible && !imeVisible) {
                // 用户用输入法自带按钮/手势收起了键盘：把焦点从隐藏输入框移走，
                // 否则部分平板 ROM 会因为编辑框仍有焦点又把键盘弹回来。
                v.post(this::releaseInputFocus);
            }
            v.setPadding(0, 0, 0, Math.max(imeBottom, navBottom));
            if (imeBottom > 0 && stickToBottom && scroll != null) {
                scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
                // 键盘动画期间布局还会变，稍后再滚一次确保最后一行可见
                scroll.postDelayed(() -> {
                    if (stickToBottom) scroll.fullScroll(View.FOCUS_DOWN);
                }, 250);
            }
            return insets;
        });
        dialog.setContentView(root);
        root.requestApplyInsets();
        Window w = dialog.getWindow();
        if (w != null) w.setBackgroundDrawable(new ColorDrawable(COLOR_BG));
    }

    private TextView barButton(String text) {
        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setTextColor(COLOR_TEXT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(8), dp(12), dp(8));
        tv.setClickable(true);
        return tv;
    }

    private LinearLayout keyRow(String[] keys) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackgroundColor(COLOR_BAR);
        row.setPadding(dp(4), dp(3), dp(4), dp(3));
        for (String key : keys) {
            TextView tv = new TextView(context);
            tv.setText(key);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setTextColor(COLOR_TEXT);
            tv.setTypeface(Typeface.MONOSPACE);
            GradientDrawable d = new GradientDrawable();
            d.setCornerRadius(dp(6));
            d.setColor(COLOR_KEY);
            tv.setBackground(d);
            tv.setClickable(true);
            tv.setOnClickListener(v -> onTerminalKey(key, tv));
            if ("Ctrl".equals(key)) ctrlKey = tv;
            if ("Alt".equals(key)) altKey = tv;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
            lp.setMargins(dp(2), 0, dp(2), 0);
            row.addView(tv, lp);
        }
        return row;
    }

    private void setKeyOn(TextView tv, boolean on) {
        if (tv == null) return;
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(6));
        d.setColor(on ? COLOR_KEY_ON : COLOR_KEY);
        tv.setBackground(d);
        tv.setTextColor(on ? 0xFF000000 : COLOR_TEXT);
    }

    private void onTerminalKey(String key, TextView tv) {
        switch (key) {
            case "Ctrl":
                ctrlSticky = !ctrlSticky;
                setKeyOn(ctrlKey, ctrlSticky);
                return;
            case "Alt":
                altSticky = !altSticky;
                setKeyOn(altKey, altSticky);
                return;
            case "Esc":
                sendInput("\u001b");
                break;
            case "Tab":
                sendInput("\t");
                break;
            case "PgUp":
                sendInput("\u001b[5~");
                break;
            case "PgDn":
                sendInput("\u001b[6~");
                break;
            case "Home":
                sendInput("\u001b[H");
                break;
            case "End":
                sendInput("\u001b[F");
                break;
            case "←":
                sendInput("\u001b[D");
                break;
            case "↓":
                sendInput("\u001b[B");
                break;
            case "↑":
                sendInput("\u001b[A");
                break;
            case "→":
                sendInput("\u001b[C");
                break;
            case "⏎":
                sendInput("\n");
                break;
            default:
                break;
        }
        clearSticky();
    }

    private void clearSticky() {
        if (ctrlSticky) {
            ctrlSticky = false;
            setKeyOn(ctrlKey, false);
        }
        if (altSticky) {
            altSticky = false;
            setKeyOn(altKey, false);
        }
    }

    /** 软键盘输入：应用粘滞 Ctrl/Alt 后转发。 */
    private void sendTyped(String typed) {
        MpTestLog.log("input", "sendTyped len=" + typed.length()
                + " echo=" + echoInput + " mode=" + activeMode
                + " text=[" + MpTestLog.escape(typed) + "]");
        // 先把 CRLF 与孤立 CR 折叠成单个 LF。否则伪终端会收到两个
        // 回车，多提交一个空行。折叠后再做首尾空行处理。
        // 是否多字符按折叠前判定：粘贴的单个 CRLF 仍算多字符，
        // 折叠成 LF 后会被下面去掉，不提交空行；单个回车键的
        // CR/LF 长度为 1，照常提交。
        boolean multiChar = typed.length() > 1;
        typed = typed.replace("\r\n", "\n").replace('\r', '\n');
        if (multiChar) {
            // 粘贴多行时去掉首尾空行。首尾换行会先提交空行或多提交一次。
            int start = 0;
            int end = typed.length();
            while (start < end && typed.charAt(start) == '\n') {
                start++;
            }
            while (end > start && typed.charAt(end - 1) == '\n') {
                end--;
            }
            if (start >= end) {
                clearSticky();
                return;
            }
            typed = typed.substring(start, end);
        }
        if (ctrlSticky && typed.length() == 1) {
            char c = Character.toUpperCase(typed.charAt(0));
            clearSticky();
            if (c >= '@' && c <= '_') {
                char ctrl = (char) (c - '@');
                // Ctrl 组合立即发送不进缓冲；Ctrl+C 同时丢弃未提交的行
                if (ctrl == '\u0003') discardLine();
                sendImmediate(String.valueOf(ctrl));
            } else {
                sendImmediate(typed);
            }
            return;
        }
        if (altSticky) {
            clearSticky();
            sendImmediate("\u001b" + typed);
            return;
        }
        clearSticky();
        if (!echoInput) {
            // 伪终端逐字直达，tty 自己回显。部分输入法用 \b 表示删除，
            // 但 tty 的 VERASE 是 DEL：原样发 \b 会被当控制字符回显成 ^H
            // 并留在行里，表现为按删除反而多出字符，必须归一成 DEL。
            sendImmediate(typed.replace('\b', '\u007f'));
            return;
        }
        // 管道行缓冲：逐字累积回显，回车整行发送；粘贴多行逐行提交
        for (int i = 0; i < typed.length(); i++) {
            char c = typed.charAt(i);
            if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < typed.length() && typed.charAt(i + 1) == '\n') i++;
                submitLine();
            } else if (c == '\u007f' || c == '\b') {
                backspaceLine();
            } else if (c < 0x20 && c != '\t') {
                sendImmediate(String.valueOf(c));
            } else {
                lineBuffer.append(c);
                echoedPending++;
                append(String.valueOf(c), COLOR_TEXT, false);
            }
        }
    }

    /** 回车提交：整行带 \n 一次性写入 stdin，本地回显换行。 */
    private void submitLine() {
        if (finished) return;
        MpTestLog.log("input", "submitLine len=" + lineBuffer.length()
                + " text=[" + MpTestLog.escape(lineBuffer) + "]");
        String line = lineBuffer.toString();
        lineBuffer.setLength(0);
        echoedPending = 0;
        append("\n", COLOR_TEXT, false);
        writeWire(line + "\n");
    }

    /** 退格：删缓冲末字并擦掉本地回显。缓冲为空时什么都不做，不删已输出内容。 */
    private void backspaceLine() {
        if (lineBuffer.length() == 0) return;
        // 按码点删，代理对（emoji 等）一次删干净，不留半个字符
        int cp = Character.codePointBefore(lineBuffer, lineBuffer.length());
        int width = Character.charCount(cp);
        lineBuffer.delete(lineBuffer.length() - width, lineBuffer.length());
        if (echoedPending > 0) {
            echoedPending = Math.max(0, echoedPending - width);
            ui.post(() -> {
                eraseOutputTail(width);
                scheduleRender();
            });
        }
    }

    /**
     * 从输出末尾擦掉 width 个字符（不跨行）。
     * 只在 UI 线程调用。供本地回显退格与 PTY 回显的退格序列共用。
     */
    private void eraseOutputTail(int width) {
        for (int n = 0; n < width; n++) {
            if (spannable.length() > 0
                    && spannable.charAt(spannable.length() - 1) != '\n') {
                spannable.delete(spannable.length() - 1, spannable.length());
            }
            if (buffer.length() > 0
                    && buffer.charAt(buffer.length() - 1) != '\n') {
                buffer.deleteCharAt(buffer.length() - 1);
            }
        }
    }

    private void discardLine() {
        lineBuffer.setLength(0);
        echoedPending = 0;
    }

    /**
     * 键盘栏/特殊键入口：管道模式回车=提交整行、退格=删缓冲，
     * 其余特殊键（Esc/Tab/方向键等）立即发送不进缓冲、不回显。
     */
    private void sendInput(String data) {
        if (echoInput) {
            if ("\n".equals(data) || "\r".equals(data)) {
                submitLine();
            } else if ("\u007f".equals(data) || "\b".equals(data)) {
                backspaceLine();
            } else {
                sendImmediate(data);
            }
            return;
        }
        // 伪终端：\b 不是 VERASE，归一成 DEL 才会真正擦除
        sendImmediate("\b".equals(data) ? "\u007f" : data);
    }

    /** 立即写入进程 stdin（伪终端逐字、管道特殊键）。 */
    private void sendImmediate(String data) {
        if (finished) return;
        writeWire(data);
    }

    private void writeWire(String data) {
        if (finished) return;
        // 伪终端按回车键的原始字节发 \r，tty 行规程/raw 程序都能认；
        // 管道的 read 按行读，发 \n。
        String wire = activeMode == ScriptExecOptions.Mode.PTY && !echoInput
                ? data.replace("\n", "\r") : data;
        ScriptExecEngine.Running r = running;
        if (r == null) return;
        inputExecutor.execute(() -> r.writeInput(wire));
    }

    private void focusSoftKeyboard() {
        if (hiddenInput == null) return;
        hiddenInput.requestFocus();
        InputMethodManager imm = (InputMethodManager)
                context.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm == null) return;
        // 焦点刚切过来时 IME 可能还没绑定，延迟一帧强制显示并重启输入连接
        hiddenInput.post(() -> {
            hiddenInput.requestFocus();
            imm.restartInput(hiddenInput);
            imm.showSoftInput(hiddenInput, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void hideSoftKeyboard() {
        if (hiddenInput == null) return;
        InputMethodManager imm = (InputMethodManager)
                context.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(hiddenInput.getWindowToken(), 0);
        }
        releaseInputFocus();
    }

    /** 焦点交给根布局，隐藏输入框不再持有焦点，键盘不会自己弹回来。 */
    private void releaseInputFocus() {
        if (hiddenInput == null || !hiddenInput.hasFocus()) return;
        View root = (View) hiddenInput.getParent();
        if (root != null) {
            root.setFocusable(true);
            root.setFocusableInTouchMode(true);
            root.requestFocus();
        }
        hiddenInput.clearFocus();
    }

    private void onBack() {
        if (imeVisible) {
            hideSoftKeyboard();
            return;
        }
        if (finished) {
            dialog.dismiss();
            return;
        }
        new AlertDialog.Builder(context)
                .setTitle(script.getName())
                .setMessage(R.string.sh_running_background_hint)
                .setPositiveButton(R.string.sh_stop_and_close, (d, which) -> {
                    userStopped = true;
                    stopProcess();
                    dialog.dismiss();
                })
                .setNeutralButton(R.string.sh_run_in_background, (d, which) -> {
                    keepRunningInBackground = true;
                    dialog.dismiss();
                    Toast.makeText(context, R.string.sh_running_in_background,
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ------------------------------------------------------------- output

    private final SpannableStringBuilder spannable = new SpannableStringBuilder();
    // ANSI SGR 状态（跨输出块保持）
    private int ansiColor = COLOR_TEXT;
    private boolean ansiBold = false;
    private boolean cursorOn = true;
    private final Runnable cursorBlink = new Runnable() {
        @Override public void run() {
            cursorOn = !cursorOn;
            renderNow();
            ui.postDelayed(this, 530);
        }
    };

    private static final int[] ANSI_COLORS = {
            0xFF000000, 0xFFCD3131, 0xFF0DBC79, 0xFFE5E510,
            0xFF2472C8, 0xFFBC3FBC, 0xFF11A8CD, 0xFFE5E5E5,
            0xFF666666, 0xFFF14C4C, 0xFF23D18B, 0xFFF5F543,
            0xFF3B8EEA, 0xFFD670D6, 0xFF29B8DB, 0xFFFFFFFF};

    private static int ansi256(int n) {
        if (n < 16) return ANSI_COLORS[Math.max(0, n)];
        if (n >= 232) {
            int v = 8 + (n - 232) * 10;
            return Color.rgb(v, v, v);
        }
        n -= 16;
        int r = n / 36, g = (n % 36) / 6, b = n % 6;
        return Color.rgb(r == 0 ? 0 : 55 + r * 40,
                g == 0 ? 0 : 55 + g * 40, b == 0 ? 0 : 55 + b * 40);
    }

    /** 输出入口（任意线程）：入合并队列，主线程限量排空解析。 */
    private void append(String text, int baseColor, boolean baseBold) {
        if (text == null || text.isEmpty()) return;
        MpTestLog.log("output", "chunk len=" + text.length()
                + " color=" + baseColor
                + " text=[" + MpTestLog.escapeChunk(text) + "]");
        synchronized (pendingOutput) {
            // 读端截断：待处理超限时丢最旧块，只留尾部
            while (pendingChars + text.length() > PENDING_MAX_CHARS
                    && !pendingOutput.isEmpty()) {
                Object[] dropped = pendingOutput.pollFirst();
                pendingChars -= ((String) dropped[0]).length();
                if (!droppedNoticeShown) {
                    droppedNoticeShown = true;
                    String notice = "[输出过多，已丢弃部分内容]\n";
                    pendingOutput.addLast(new Object[]{notice, COLOR_NOTICE, false});
                    pendingChars += notice.length();
                }
            }
            String chunk = text.length() > PENDING_MAX_CHARS
                    ? text.substring(text.length() - PENDING_MAX_CHARS) : text;
            pendingOutput.addLast(new Object[]{chunk, baseColor, baseBold});
            pendingChars += chunk.length();
            if (drainScheduled) return;
            drainScheduled = true;
        }
        ui.post(this::drainPendingOutput);
    }

    /** 主线程排空：每轮最多解析 DRAIN_BUDGET_CHARS，剩余下轮继续。 */
    private void drainPendingOutput() {
        boolean reschedule = false;
        try {
            int budget = DRAIN_BUDGET_CHARS;
            while (budget > 0) {
                Object[] item;
                synchronized (pendingOutput) {
                    item = pendingOutput.pollFirst();
                    if (item == null) return;
                    pendingChars -= ((String) item[0]).length();
                }
                budget -= ((String) item[0]).length();
                appendParsedSafely(item);
            }
            synchronized (pendingOutput) {
                reschedule = !pendingOutput.isEmpty();
            }
        } catch (RuntimeException e) {
            Log.e("ScriptRunDialog", "drainPendingOutput failed", e);
            synchronized (pendingOutput) {
                reschedule = !pendingOutput.isEmpty();
            }
        } finally {
            if (reschedule) {
                // Keep the flag set. The posted round owns the queue.
                ui.post(this::drainPendingOutput);
            } else {
                synchronized (pendingOutput) {
                    // New output can arrive after the empty check.
                    // Keep its drain task. Do not clear its flag here.
                    if (pendingOutput.isEmpty()) drainScheduled = false;
                    else ui.post(this::drainPendingOutput);
                }
            }
        }
    }

    /** 复制/选择复制前把待处理输出全部解析进 buffer。主线程调用。 */
    private void flushPendingOutput() {
        try {
            while (true) {
                Object[] item;
                synchronized (pendingOutput) {
                    item = pendingOutput.pollFirst();
                    if (item == null) return;
                    pendingChars -= ((String) item[0]).length();
                }
                appendParsedSafely(item);
            }
        } catch (RuntimeException e) {
            Log.e("ScriptRunDialog", "flushPendingOutput failed", e);
        } finally {
            synchronized (pendingOutput) {
                if (pendingOutput.isEmpty()) {
                    drainScheduled = false;
                } else if (!drainScheduled) {
                    drainScheduled = true;
                    ui.post(this::drainPendingOutput);
                }
            }
        }
    }

    private void appendParsedSafely(Object[] item) {
        try {
            appendParsed((String) item[0], (Integer) item[1], (Boolean) item[2]);
        } catch (RuntimeException e) {
            // Skip this chunk. Keep later output visible.
            Log.e("ScriptRunDialog", "appendParsed failed", e);
        }
    }

    /** 解析一段输出里的 ANSI 转义（SGR 前景色/粗体/重置/256色/真彩色），其余序列剥掉。 */
    private void appendParsed(String text, int baseColor, boolean baseBold) {
        {
            int i = 0;
            StringBuilder plain = new StringBuilder();
            while (i < text.length()) {
                char c = text.charAt(i);
                if (c == '\u001b' && i + 1 < text.length() && text.charAt(i + 1) == '[') {
                    int j = i + 2;
                    while (j < text.length() && !Character.isLetter(text.charAt(j))) j++;
                    if (j >= text.length()) break;
                    if (plain.length() > 0) {
                        appendSegment(plain.toString(), baseColor, baseBold);
                        plain.setLength(0);
                    }
                    char fin = text.charAt(j);
                    if (fin == 'm') {
                        applySgr(text.substring(i + 2, j), baseColor, baseBold);
                    } else if (fin == 'K') {
                        // 擦除行：2K/1K 擦当前行；0K 是擦到行尾，
                        // 本模型光标恒在末尾，无事可做（不能截掉整行，
                        // 否则 readline 的 ESC[D+ESC[K 删字会把提示符也删掉）
                        int mode = parseCsiParam(text.substring(i + 2, j), 0);
                        if (mode != 0) truncateCurrentLine();
                    } else if (fin == 'D') {
                        // 光标左移 n 格：追加模型里等价于擦掉末尾 n 字。
                        // readline 删字常用 ESC[D 后接 ESC[K 或空格重绘。
                        eraseOutputTail(Math.min(1000, parseCsiParam(text.substring(i + 2, j), 1)));
                    } else if (fin == 'A') {
                        // 光标上移 n 行：删掉末尾 n 行再重绘
                        int n = Math.min(1000,
                                parseCsiParam(text.substring(i + 2, j), 1));
                        for (int k = 0; k < n; k++) deleteLastLine();
                    }
                    i = j + 1;
                } else if (c == '\u001b') {
                    i += 2; // 跳过其它转义
                } else if (c == '\b' || c == '\u007f') {
                    // 退格回显：tty 擦字发的是 BS+空格+BS。
                    // 不解释就会把 BS/DEL 当普通字符追加，越删越多。
                    if (plain.length() > 0) {
                        appendSegment(plain.toString(), baseColor, baseBold);
                        plain.setLength(0);
                    }
                    eraseOutputTail(1);
                    i++;
                } else if (c < 0x20 && c != '\n' && c != '\t') {
                    i++; // 其余控制字符不打印，避免方框/乱码累积
                } else if (c == '\r') {
                    // \r\n 当换行；单独 \r 是回行首重绘（进度条/菜单刷新），
                    // 截掉当前行让后续文字覆盖，否则多行叠印在一起。
                    if (plain.length() > 0) {
                        appendSegment(plain.toString(), baseColor, baseBold);
                        plain.setLength(0);
                    }
                    if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                        plain.append('\n');
                        i += 2;
                    } else {
                        truncateCurrentLine();
                        i++;
                    }
                } else {
                    plain.append(c);
                    i++;
                }
            }
            if (plain.length() > 0) appendSegment(plain.toString(), baseColor, baseBold);
            if (spannable.length() > MAX_CHARS) {
                int cut = spannable.length() - MAX_CHARS / 2;
                spannable.delete(0, cut);
                buffer.delete(0, Math.min(cut, buffer.length()));
            }
            scheduleRender();
        }
    }

    private static int parseCsiParam(String params, int def) {
        try {
            return params.isEmpty() ? def : Integer.parseInt(params.split(";")[0]);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** 截掉输出末尾当前行（最后一个换行之后的内容），供 \r/擦行重绘覆盖。 */
    private void truncateCurrentLine() {
        int nl = lastNewline(spannable);
        if (nl + 1 < spannable.length()) spannable.delete(nl + 1, spannable.length());
        int bnl = buffer.lastIndexOf("\n");
        if (bnl + 1 < buffer.length()) buffer.setLength(bnl + 1);
    }

    private void deleteLastLine() {
        truncateCurrentLine();
        int nl = lastNewline(spannable);
        if (nl >= 0) spannable.delete(nl, spannable.length());
        int bnl = buffer.lastIndexOf("\n");
        if (bnl >= 0) buffer.setLength(bnl);
    }

    private static int lastNewline(CharSequence cs) {
        for (int i = cs.length() - 1; i >= 0; i--) {
            if (cs.charAt(i) == '\n') return i;
        }
        return -1;
    }

    private void applySgr(String params, int baseColor, boolean baseBold) {
        if (params.isEmpty()) params = "0";
        String[] parts = params.split(";");
        for (int k = 0; k < parts.length; k++) {
            int code;
            try {
                code = parts[k].isEmpty() ? 0 : Integer.parseInt(parts[k]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (code == 0) {
                ansiColor = baseColor;
                ansiBold = baseBold;
            } else if (code == 1) {
                ansiBold = true;
            } else if (code == 22) {
                ansiBold = false;
            } else if (code >= 30 && code <= 37) {
                ansiColor = ANSI_COLORS[code - 30];
            } else if (code >= 90 && code <= 97) {
                ansiColor = ANSI_COLORS[code - 90 + 8];
            } else if (code == 39) {
                ansiColor = baseColor;
            } else if (code == 38 && k + 2 < parts.length && "5".equals(parts[k + 1])) {
                try { ansiColor = ansi256(Integer.parseInt(parts[k + 2])); } catch (Exception ignored) { }
                k += 2;
            } else if (code == 38 && k + 4 < parts.length && "2".equals(parts[k + 1])) {
                try {
                    ansiColor = Color.rgb(Integer.parseInt(parts[k + 2]),
                            Integer.parseInt(parts[k + 3]), Integer.parseInt(parts[k + 4]));
                } catch (Exception ignored) { }
                k += 4;
            }
            // 背景色等其它 SGR 忽略
        }
    }

    private void appendSegment(String text, int baseColor, boolean baseBold) {
        int color = ansiColor != COLOR_TEXT ? ansiColor : baseColor;
        boolean bold = ansiBold || baseBold;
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
    }

    private void renderNow() {
        if (outputTv == null) return;
        // 后台/最小化时不渲染：输出照常累积，恢复时 restore() 重绘。
        // 避免每 50ms 复制整段文本排版却没人看。
        if (dialog == null || !dialog.isShowing()) return;
        if (finished) {
            outputTv.setText(spannable);
        } else {
            SpannableStringBuilder shown = new SpannableStringBuilder(spannable);
            shown.append(cursorOn ? "\u2588" : " ");
            outputTv.setText(shown);
        }
        if (stickToBottom) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    /** 合并高频输出，约每 50ms 刷新一次界面。 */
    private void scheduleRender() {
        if (renderScheduled) return;
        renderScheduled = true;
        ui.postDelayed(() -> {
            renderScheduled = false;
            renderNow();
        }, 50);
    }

    /** 右上角三点菜单：白底黑字下拉。 */
    private void showOverflowMenu(View anchor) {
        Context light = new android.view.ContextThemeWrapper(
                context, android.R.style.Theme_DeviceDefault_Light);
        PopupMenu menu = new PopupMenu(light, anchor);
        menu.getMenu().add(0, 1, 0, R.string.sh_minimize);
        menu.getMenu().add(0, 2, 1, R.string.sh_stop_execution);
        menu.getMenu().add(0, 3, 2, R.string.sh_copy_output);
        menu.getMenu().add(0, 5, 3, R.string.sh_select_copy);
        menu.getMenu().add(0, 4, 4, R.string.sh_clear_screen);
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    minimize();
                    return true;
                case 2:
                    if (!finished) {
                        userStopped = true;
                        stopProcess();
                    }
                    return true;
                case 3:
                    copyOutput();
                    return true;
                case 5:
                    openSelectCopy();
                    return true;
                case 4:
                    clearScreen();
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    /** 最小化：收起终端回文件列表，进程与输出累积继续，悬浮入口可恢复。 */
    private void minimize() {
        keepRunningInBackground = true;
        dialog.hide();
        if (!(context instanceof Activity)) {
            Toast.makeText(context, R.string.sh_running_in_background,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Activity activity = (Activity) context;
        FrameLayout decor = (FrameLayout) activity.getWindow().getDecorView();
        removeFloatingEntry();
        TextView entry = new TextView(context);
        entry.setText(finished ? "终端" : "终端运行中");
        entry.setTextColor(0xFFFFFFFF);
        entry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        entry.setTypeface(Typeface.DEFAULT_BOLD);
        entry.setGravity(Gravity.CENTER);
        entry.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(20));
        bg.setColor(0xE61F1F1F);
        entry.setBackground(bg);
        entry.setOnClickListener(v -> restore());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        lp.setMargins(0, 0, dp(16), dp(72));
        decor.addView(entry, lp);
        floatingEntry = entry;
    }

    private void removeFloatingEntry() {
        if (floatingEntry != null && floatingEntry.getParent() instanceof ViewGroup) {
            ((ViewGroup) floatingEntry.getParent()).removeView(floatingEntry);
        }
        floatingEntry = null;
    }

    /** 从悬浮入口恢复终端，输出完整保留。 */
    private void restore() {
        removeFloatingEntry();
        keepRunningInBackground = false;
        dialog.show();
        Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
        }
        renderNow();
    }

    private void clearScreen() {
        synchronized (pendingOutput) {
            pendingOutput.clear();
            pendingChars = 0;
        }
        ui.post(() -> {
            spannable.clear();
            buffer.setLength(0);
            renderNow();
        });
    }

    /** 复制全部终端输出（菜单用；长按输出区是选择复制）。 */
    private void copyOutput() {
        flushPendingOutput();
        if (buffer.length() == 0) {
            Toast.makeText(context, R.string.sh_no_output, Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            ClipData clip = ClipData.newPlainText("script output", buffer.toString());
            if (Build.VERSION.SDK_INT >= 33) {
                // 输出可能含密钥，标记敏感，防剪贴板预览/历史泄露
                android.os.PersistableBundle extras = new android.os.PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(extras);
            }
            cm.setPrimaryClip(clip);
            Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 选择复制：把当前输出快照放进可选中文本页，长按文字后拖动
     * 两端手柄选一段，用系统菜单复制。快照不随新输出刷新，
     * 免得选择被实时渲染冲掉；终端本身不受影响。
     */
    private void openSelectCopy() {
        flushPendingOutput();
        if (buffer.length() == 0) {
            Toast.makeText(context, R.string.sh_no_output, Toast.LENGTH_SHORT).show();
            return;
        }
        hideSoftKeyboard();
        Dialog selectDialog = new Dialog(context,
                android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(COLOR_BAR);
        bar.setPadding(dp(14), dp(6), dp(8), dp(6));
        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(context);
        title.setText(R.string.sh_select_copy);
        title.setTextColor(COLOR_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);
        TextView hint = new TextView(context);
        hint.setTextColor(0xFF9E9E9E);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        titleCol.addView(hint);
        bar.addView(titleCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView refreshBtn = barButton(context.getString(R.string.sh_refresh_snapshot));
        bar.addView(refreshBtn);
        TextView closeBtn = barButton(context.getString(R.string.close));
        closeBtn.setOnClickListener(v -> selectDialog.dismiss());
        bar.addView(closeBtn);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView selectTv = new TextView(context);
        selectTv.setTextColor(COLOR_TEXT);
        selectTv.setTypeface(Typeface.MONOSPACE);
        selectTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        selectTv.setTextIsSelectable(true);
        selectTv.setFocusable(true);
        selectTv.setFocusableInTouchMode(true);
        selectTv.setPadding(dp(10), dp(8), dp(10), dp(8));
        ScrollView selectScroll = new ScrollView(context);
        selectScroll.setBackgroundColor(COLOR_BG);
        selectScroll.addView(selectTv, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(selectScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        selectDialog.setContentView(root);
        Window w = selectDialog.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(COLOR_BG));
        }
        // 快照：上限内取尾部，页眉明示已暂停更新；刷新按钮手动更新。
        // 首次打开停在最新输出；刷新保留滚动位置，不冲掉正在看的
        // 位置（选区会被 setText 清掉，这是刷新本身的代价）。
        boolean[] snapshotOpened = {false};
        Runnable applySnapshot = () -> {
            int len = spannable.length();
            boolean truncated = len > SELECT_SNAPSHOT_MAX;
            int start = 0;
            if (truncated) {
                start = len - SELECT_SNAPSHOT_MAX;
                // 切点对齐到下一行首，避免半行开头与孤立代理字符
                int nl = -1;
                for (int i = start; i < Math.min(len, start + 4096); i++) {
                    if (spannable.charAt(i) == '\n') { nl = i; break; }
                }
                if (nl >= 0) start = nl + 1;
                else if (start < len && Character.isLowSurrogate(spannable.charAt(start))) start++;
            }
            CharSequence snap = truncated ? spannable.subSequence(start, len) : spannable;
            int scrollY = selectScroll.getScrollY();
            selectTv.setText(new SpannableStringBuilder(snap));
            String snapHint = truncated
                    ? context.getString(R.string.sh_select_copy_truncated, SELECT_SNAPSHOT_MAX)
                    : context.getString(R.string.sh_select_copy_snapshot);
            hint.setText(snapHint + "\n"
                    + context.getString(R.string.sh_select_copy_hint));
            if (!snapshotOpened[0]) {
                snapshotOpened[0] = true;
                selectScroll.post(() -> selectScroll.fullScroll(View.FOCUS_DOWN));
            } else {
                selectScroll.post(() -> selectScroll.scrollTo(0, scrollY));
            }
        };
        refreshBtn.setOnClickListener(v -> applySnapshot.run());
        applySnapshot.run();
        selectDialog.show();
    }

    // ----------------------------------------------------------- running

    private void runScript() {
        int exit = -1;
        // 先建句柄再启动：ROOT 探测最长约 60 秒，期间点停止靠句柄取消，
        // 取消后脚本绝不启动（不再是先启动再被停）。
        ScriptExecEngine.Running handle =
                ScriptExecEngine.createHandle(context, options);
        pendingHandle = handle;
        if (userStopped) handle.cancel();
        try {
            ScriptExecEngine.Running r = ScriptExecEngine.start(
                    handle, script, new ScriptExecEngine.Listener() {
                        @Override
                        public void onStdout(String text) {
                            append(text, COLOR_TEXT, false);
                        }

                        @Override
                        public void onStderr(String text) {
                            append(text, COLOR_ERROR, false);
                        }

                        @Override
                        public void onNotice(String text) {
                            append(text, COLOR_NOTICE, false);
                        }
                    });
            running = r;
            // 发生回退时按实际通道决定回显：伪终端由 tty 回显，原生 su 本地回显
            activeMode = r.actualMode();
            echoInput = activeMode != ScriptExecOptions.Mode.PTY;
            if (userStopped) r.stop();
            exit = r.awaitExit();
        } catch (Exception e) {
            if (!userStopped) {
                append("\n" + e.getMessage() + "\n", COLOR_ERROR, false);
            }
        }
        finish(exit);
    }

    private void finish(int exit) {
        MpTestLog.log("exec", "dialog finish exit=" + exit
                + " userStopped=" + userStopped);
        finished = true;
        ui.removeCallbacks(cursorBlink);
        final boolean ok = exit == 0;
        final String line = userStopped
                ? context.getString(R.string.sh_process_stopped)
                : context.getString(R.string.sh_process_finished, exit);
        final int color = (ok && !userStopped) ? COLOR_PROMPT : COLOR_ERROR;
        append("\n" + line + "\n", color, true);
        ui.post(() -> {
            if (stopBtn != null) {
                stopBtn.setEnabled(false);
                stopBtn.setAlpha(0.3f);
            }
            if (floatingEntry instanceof TextView) {
                ((TextView) floatingEntry).setText("终端");
            }
        });
    }

    private void stopProcess() {
        MpTestLog.log("exec", "stop pressed finished=" + finished);
        if (finished) return;
        ScriptExecEngine.Running r = running;
        if (r != null) {
            r.stop();
        } else if (pendingHandle != null) {
            // 还在 ROOT 探测/启动阶段：取消，脚本不会启动
            pendingHandle.cancel();
        }
    }

    /**
     * 承接软键盘的隐藏输入框：拦截 IME 的 commitText/deleteSurroundingText/
     * sendKeyEvent 直接转发到进程，composing 文本不发送，避免重复/提前输入。
     */
    private final class TerminalInput extends EditText {
        TerminalInput(Context ctx) {
            super(ctx);
            // 哨兵字符：输入内容全部被拦截转发、从不写进 Editable，
            // 框里若为空，很多输入法判定“光标前无字”后按删除键
            // 什么都不发（或发 deleteSurroundingText(0,0)），删除无反应。
            // 放一个哨兵并把光标停在它后面，输入法才会正常发删除请求；
            // 所有删除/提交都被下面拦截，哨兵本身永远不会被删掉或发送。
            setText("\u200b");
            setSelection(1);
        }

        /** 硬件键盘直达 View，不经 InputConnection，必须同样拦截，
         *  否则退格会删哨兵、字符会写进隐藏框而不是终端。 */
        @Override
        public boolean onKeyDown(int keyCode, KeyEvent event) {
            switch (keyCode) {
                case KeyEvent.KEYCODE_DEL:
                    sendInput("\u007f");
                    return true;
                case KeyEvent.KEYCODE_FORWARD_DEL:
                    if (!echoInput) sendInput("\u001b[3~");
                    return true;
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                    sendInput("\n");
                    return true;
                case KeyEvent.KEYCODE_TAB:
                    sendInput("\t");
                    return true;
                case KeyEvent.KEYCODE_ESCAPE:
                    sendInput("\u001b");
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    sendInput("\u001b[A");
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    sendInput("\u001b[B");
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    sendInput("\u001b[C");
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    sendInput("\u001b[D");
                    return true;
                default:
                    break;
            }
            int unicode = event.getUnicodeChar();
            if (unicode != 0 && !event.isCtrlPressed()) {
                sendTyped(String.valueOf((char) unicode));
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            InputConnection base = super.onCreateInputConnection(outAttrs);
            if (base == null) return null;
            outAttrs.imeOptions |= EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | EditorInfo.IME_FLAG_NO_FULLSCREEN;
            outAttrs.inputType = android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    | android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
            return new InputConnectionWrapper(base, true) {
                /** 拼音等组合输入进行中：组合文本还没发给终端，
                 *  此时删除键删的是组合文本，输入法自己会更新 composing，
                 *  不能再转发给终端，否则会误删已输入的字符。 */
                private boolean composing;
                private String composingText = "";
                /** 上次回车提交时刻。部分输入法一次点按同时发
                 *  performEditorAction 与 Enter 键事件，用它去重。 */
                private long lastEnterSubmitAt;

                /** 回车提交统一入口：先把未提交的组合文本发出去，
                 *  再走与 Enter 键相同的 sendInput("\n")。
                 *  50ms 内的第二次触发视为同一次点按的重复事件，
                 *  忽略；长按 Enter 的重复键事件 force 放行。 */
                private boolean submitEnterOnce(boolean force) {
                    long now = SystemClock.uptimeMillis();
                    if (!force && now - lastEnterSubmitAt < 50) return true;
                    lastEnterSubmitAt = now;
                    composing = false;
                    if (composingText.length() > 0) {
                        String text = composingText;
                        composingText = "";
                        sendTyped(text);
                    }
                    sendInput("\n");
                    return true;
                }

                @Override
                public boolean performEditorAction(int editorAction) {
                    MpTestLog.log("input", "editorAction=" + editorAction);
                    // 部分输入法的回车键不发 Enter 键事件，只发编辑
                    // 动作（Done/Go/Send 等）。终端里任何编辑动作都
                    // 等同回车提交，不转发给底层 EditText。
                    return submitEnterOnce(false);
                }

                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    MpTestLog.log("input", "commitText len="
                            + (text == null ? -1 : text.length())
                            + " text=[" + MpTestLog.escape(text) + "]");
                    composing = false;
                    composingText = "";
                    if (text != null && text.length() > 0) {
                        sendTyped(text.toString());
                    }
                    return true;
                }

                @Override
                public boolean setComposingText(CharSequence text, int newCursorPosition) {
                    // 拼音等 composing 阶段不发送，等 commitText。
                    // 保存最后的组合文本。部分输入法只调用 finishComposingText。
                    composingText = text == null ? "" : text.toString();
                    composing = composingText.length() > 0;
                    return true;
                }

                @Override
                public boolean finishComposingText() {
                    MpTestLog.log("input", "finishComposing len="
                            + composingText.length()
                            + " text=[" + MpTestLog.escape(composingText) + "]");
                    composing = false;
                    if (composingText.length() > 0) {
                        String text = composingText;
                        composingText = "";
                        sendTyped(text);
                    }
                    return true;
                }

                private boolean handleDelete(int beforeLength, int afterLength) {
                    if (composing) return true;
                    int before = beforeLength;
                    // 部分输入法在“无字可删”时发 (0,0) 表示一次退格
                    if (before <= 0 && afterLength <= 0) before = 1;
                    for (int i = 0; i < before; i++) sendInput("\u007f");
                    // 向后删除只对伪终端有意义；管道行缓冲无光标概念，忽略，
                    // 避免把转义序列塞进待提交行
                    if (!echoInput) {
                        for (int i = 0; i < afterLength; i++) sendInput("\u001b[3~");
                    }
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    return handleDelete(beforeLength, afterLength);
                }

                @Override
                public boolean deleteSurroundingTextInCodePoints(
                        int beforeLength, int afterLength) {
                    // 新版输入法（Gboard 等）走这个接口；不覆写会转发给
                    // 底层 EditText 连接，删的是隐藏框（哨兵），终端无反应
                    return handleDelete(beforeLength, afterLength);
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        switch (event.getKeyCode()) {
                            case KeyEvent.KEYCODE_DEL:
                                // 组合输入中删的是组合文本，不转发终端
                                if (!composing) sendInput("\u007f");
                                return true;
                            case KeyEvent.KEYCODE_FORWARD_DEL:
                                if (!composing && !echoInput) sendInput("\u001b[3~");
                                return true;
                            case KeyEvent.KEYCODE_ENTER:
                            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                                // 与 performEditorAction 共用去重入口；
                                // 长按重复事件放行，终端里长按回车
                                // 本就应连续提交。
                                return submitEnterOnce(event.getRepeatCount() > 0);
                            case KeyEvent.KEYCODE_TAB:
                                sendInput("\t");
                                return true;
                            case KeyEvent.KEYCODE_ESCAPE:
                                sendInput("\u001b");
                                return true;
                            case KeyEvent.KEYCODE_DPAD_UP:
                                sendInput("\u001b[A");
                                return true;
                            case KeyEvent.KEYCODE_DPAD_DOWN:
                                sendInput("\u001b[B");
                                return true;
                            case KeyEvent.KEYCODE_DPAD_RIGHT:
                                sendInput("\u001b[C");
                                return true;
                            case KeyEvent.KEYCODE_DPAD_LEFT:
                                sendInput("\u001b[D");
                                return true;
                            default:
                                break;
                        }
                        int unicode = event.getUnicodeChar();
                        if (unicode != 0 && !event.isCtrlPressed()) {
                            sendTyped(String.valueOf((char) unicode));
                            return true;
                        }
                    }
                    return true;
                }
            };
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }
    }
}
