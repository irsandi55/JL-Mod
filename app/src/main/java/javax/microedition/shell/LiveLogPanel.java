/*
 * Copyright 2026
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package javax.microedition.shell;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;

import ru.playsoftware.j2meloader.R;

/**
 * Small, resizable live logcat window shown above the MIDlet display.
 * Only log messages from this emulator process are displayed.
 */
final class LiveLogPanel extends FrameLayout {
    private static final int MAX_LINES = 500;
    private static final String CLIP_LABEL = "JL-Mod live log";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private final TextView logText;
    private final ScrollView logScroll;
    private final LinearLayout logBody;
    private final int minWidth;
    private final int minHeight;
    private final int maxWidth;
    private final int maxHeight;

    private int panelWidth;
    private int panelHeight;
    private boolean collapsed;
    private boolean renderPending;
    private volatile boolean running;
    private volatile java.lang.Process logcatProcess;
    private Thread readerThread;
    private TextView collapseButton;

    LiveLogPanel(Context context) {
        super(context);

        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        int margin = dp(8);
        maxWidth = Math.max(dp(180), metrics.widthPixels - margin * 2);
        maxHeight = Math.max(dp(120), (int) (metrics.heightPixels * 0.72f));
        minWidth = Math.min(dp(190), maxWidth);
        minHeight = Math.min(dp(132), maxHeight);
        panelWidth = clamp((int) (metrics.widthPixels * 0.43f), minWidth, maxWidth);
        panelHeight = clamp((int) (metrics.heightPixels * 0.30f), minHeight, maxHeight);

        GradientDrawable panelBackground = new GradientDrawable();
        panelBackground.setColor(Color.argb(224, 20, 22, 26));
        panelBackground.setCornerRadius(dp(8));
        panelBackground.setStroke(dp(1), Color.argb(150, 180, 180, 180));
        setBackground(panelBackground);
        setElevation(dp(8));
        setClipToPadding(true);

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        addView(container, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(6), dp(2), dp(4), dp(2));
        header.setBackgroundColor(Color.argb(235, 35, 39, 46));
        container.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)));

        TextView title = new TextView(context);
        title.setText(R.string.live_log_title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(11);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1));

        addHeaderButton(header, "−", context.getString(R.string.live_log_shrink),
                () -> resize(-1));
        addHeaderButton(header, "+", context.getString(R.string.live_log_enlarge),
                () -> resize(1));
        addHeaderButton(header, context.getString(R.string.live_log_copy),
                context.getString(R.string.live_log_copy), this::copyLogs);

        collapseButton = addHeaderButton(header, "▾",
                context.getString(R.string.live_log_hide), this::toggleCollapsed);

        logBody = new LinearLayout(context);
        logBody.setOrientation(LinearLayout.VERTICAL);
        container.addView(logBody, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        logScroll = new ScrollView(context);
        logScroll.setFillViewport(true);
        logScroll.setClipToPadding(false);
        logBody.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        logText = new TextView(context);
        logText.setTextColor(Color.rgb(225, 231, 238));
        logText.setTextSize(9);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setPadding(dp(7), dp(6), dp(7), dp(6));
        logText.setTextIsSelectable(true);
        logText.setText(R.string.live_log_waiting);
        logScroll.addView(logText, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    int getInitialWidth() {
        return panelWidth;
    }

    int getInitialHeight() {
        return panelHeight;
    }

    void start() {
        if (running) {
            return;
        }
        running = true;
        appendLog(getContext().getString(R.string.live_log_started));
        readerThread = new Thread(this::readLogcat, "JL-Mod-LiveLog");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    void stop() {
        running = false;
        java.lang.Process process = logcatProcess;
        if (process != null) {
            process.destroy();
            logcatProcess = null;
        }
        Thread thread = readerThread;
        if (thread != null) {
            thread.interrupt();
            readerThread = null;
        }
    }

    private void readLogcat() {
        try {
            ProcessBuilder builder = new ProcessBuilder("logcat", "-v", "threadtime");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                builder.command().add("--pid=" + Process.myPid());
            }
            builder.redirectErrorStream(true);
            java.lang.Process process = builder.start();
            logcatProcess = process;

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while (running && (line = reader.readLine()) != null) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N && !isCurrentProcessLine(line)) {
                        continue;
                    }
                    appendLog(line);
                }
            } finally {
                logcatProcess = null;
                process.destroy();
            }
        } catch (IOException | SecurityException error) {
            appendLog(getContext().getString(R.string.live_log_error, error.toString()));
        }
    }

    private boolean isCurrentProcessLine(String line) {
        String[] parts = line.trim().split("\\s+", 5);
        if (parts.length < 4) {
            return false;
        }
        try {
            return Integer.parseInt(parts[2]) == Process.myPid();
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private void appendLog(String line) {
        boolean scheduleRender = false;
        synchronized (logLines) {
            logLines.addLast(line);
            while (logLines.size() > MAX_LINES) {
                logLines.removeFirst();
            }
            if (!renderPending) {
                renderPending = true;
                scheduleRender = true;
            }
        }
        if (scheduleRender) {
            mainHandler.post(this::renderLogs);
        }
    }

    private void renderLogs() {
        StringBuilder builder = new StringBuilder();
        synchronized (logLines) {
            renderPending = false;
            for (String line : logLines) {
                builder.append(line).append('\n');
            }
        }

        boolean wasAtBottom = logScroll.getChildCount() == 0
                || logScroll.getScrollY() + logScroll.getHeight()
                >= logScroll.getChildAt(0).getHeight() - dp(24);
        logText.setText(builder);
        if (wasAtBottom) {
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private String getLogText() {
        StringBuilder builder = new StringBuilder();
        synchronized (logLines) {
            for (String line : logLines) {
                builder.append(line).append('\n');
            }
        }
        return builder.toString().trim();
    }

    private void copyLogs() {
        String text = getLogText();
        if (text.isEmpty()) {
            Toast.makeText(getContext(), R.string.live_log_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager clipboard = (ClipboardManager)
                getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text));
            Toast.makeText(getContext(), R.string.live_log_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private void resize(int direction) {
        panelWidth = clamp(panelWidth + direction * dp(44), minWidth, maxWidth);
        panelHeight = clamp(panelHeight + direction * dp(34), minHeight, maxHeight);
        ViewGroup.LayoutParams params = getLayoutParams();
        if (params != null) {
            params.width = panelWidth;
            params.height = collapsed ? dp(38) : panelHeight;
            setLayoutParams(params);
        }
    }

    private void toggleCollapsed() {
        collapsed = !collapsed;
        logBody.setVisibility(collapsed ? GONE : VISIBLE);
        collapseButton.setText(collapsed ? "▸" : "▾");
        collapseButton.setContentDescription(getContext().getString(
                collapsed ? R.string.live_log_show : R.string.live_log_hide));
        ViewGroup.LayoutParams params = getLayoutParams();
        if (params != null) {
            params.height = collapsed ? dp(38) : panelHeight;
            setLayoutParams(params);
        }
    }

    private TextView addHeaderButton(LinearLayout parent, String label,
                                     String description, Runnable action) {
        TextView button = new TextView(getContext());
        button.setText(label);
        button.setTextColor(Color.WHITE);
        button.setTextSize(11);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(6), 0, dp(6), 0);
        button.setMinWidth(dp(28));
        button.setBackgroundColor(Color.TRANSPARENT);
        button.setContentDescription(description);
        button.setOnClickListener(view -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        params.leftMargin = dp(2);
        parent.addView(button, params);
        return button;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }
}
