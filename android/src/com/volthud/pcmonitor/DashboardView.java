package com.volthud.pcmonitor;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class DashboardView extends View {
    public interface Callbacks {
        void onOpenConnect();
        void onOpenSettings();
        void onCycleTheme();
        void onToggleFullscreen();
        void onVolumeSet(int value);
        void onVolumeDelta(int delta);
        void onMuteToggle();
        void onConnectDiscovered(String ip, int port);
    }

    private final TelemetryState state;
    private final Callbacks callbacks;
    private ThemePalette theme = ThemePalette.ALL[0];

    // Nothing OS signature typography: Doto (NDot-style circular matrix) + Space Mono
    private final Typeface tfDotBold;
    private final Typeface tfDotMed;
    private final Typeface tfTech;

    // Smooth animated display values
    private float dispCpu = 0f;
    private float dispGpu = 0f;
    private float dispIgpu = 0f;
    private float dispRam = 0f;
    private float dispRmsL = 0f;
    private float dispRmsR = 0f;
    private float dispPeakL = 0f;
    private float dispPeakR = 0f;
    private float dispVol = 0f;
    private float fanAngle1 = 0f;
    private float fanAngle2 = 0f;
    private float scanPhase = 0f;
    private float pulsePhase = 0f;
    private final float[] dispBands = new float[TelemetryState.NUM_BANDS];
    private final float[] peakBands = new float[TelemetryState.NUM_BANDS];
    private final float[] peakHoldTimers = new float[TelemetryState.NUM_BANDS];
    private final float[] dispCores = new float[32];

    // Reusable drawing primitives
    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDotSmall = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTech = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGridDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rTmp = new RectF();
    private final RectF rTmp2 = new RectF();
    private final Path pathTmp = new Path();
    private final DashPathEffect dashEffect = new DashPathEffect(new float[] { 4f, 6f }, 0f);

    // Hitboxes for interactive touch controls
    private final RectF hbStatus = new RectF();
    private final RectF hbTheme = new RectF();
    private final RectF hbSettings = new RectF();
    private final RectF hbFullscreen = new RectF();
    private final RectF hbVolSlider = new RectF();
    private final RectF hbVolMinus = new RectF();
    private final RectF hbVolMute = new RectF();
    private final RectF hbVolPlus = new RectF();
    private final RectF hbManualIp = new RectF();
    private final RectF[] hbDiscovered = new RectF[] {
        new RectF(), new RectF(), new RectF(), new RectF()
    };
    private final String[] discIp = new String[4];
    private final int[] discPort = new int[4];
    private int discCount = 0;

    private boolean draggingVolume = false;
    private long lastVolSendMs = 0L;
    private long lastFrameNs = 0L;
    private boolean overlayVisible = true;
    private int pressedBtn = 0; // 1=minus, 2=mute, 3=plus

    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private final Date nowDate = new Date();
    private String cachedClock = "";
    private long lastClockSec = 0L;

    public DashboardView(Context context, TelemetryState state, Callbacks callbacks) {
        super(context);
        this.state = state;
        this.callbacks = callbacks;

        tfDotBold = loadDotFont(context, 820, 100);
        tfDotMed = loadDotFont(context, 650, 100);
        tfTech = loadTechFont(context);

        pStroke.setStyle(Paint.Style.STROKE);
        pFill.setStyle(Paint.Style.FILL);
        pGridDot.setStyle(Paint.Style.FILL);

        pDot.setTypeface(tfDotBold);
        pDotSmall.setTypeface(tfDotMed);
        pTech.setTypeface(tfTech);
        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    private static Typeface loadDotFont(Context ctx, int weight, int roundness) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                Typeface tf = new Typeface.Builder(ctx.getAssets(), "fonts/doto.ttf")
                    .setFontVariationSettings("'wght' " + weight + ", 'ROND' " + roundness)
                    .build();
                if (tf != null) return tf;
            }
            return Typeface.createFromAsset(ctx.getAssets(), "fonts/doto.ttf");
        } catch (Exception ignored) {
            return Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
        }
    }

    private static Typeface loadTechFont(Context ctx) {
        try {
            return Typeface.createFromAsset(ctx.getAssets(), "fonts/space_mono.ttf");
        } catch (Exception ignored) {
            return Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL);
        }
    }

    public void setTheme(ThemePalette t) {
        this.theme = t;
        invalidate();
    }

    public void setForceOverlay(boolean visible) {
        this.overlayVisible = visible;
        invalidate();
    }

    private float u(float w, float h) {
        return Math.min(w, h) / 720f;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (Math.max(0, Math.min(255, alpha)) << 24);
    }

    private static String fmtBytes(long bps) {
        if (bps < 1024L) return bps + " B/S";
        if (bps < 1024L * 1024L) return String.format(Locale.US, "%.0f KB/S", bps / 1024f);
        if (bps < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB/S", bps / (1024f * 1024f));
        return String.format(Locale.US, "%.2f GB/S", bps / (1024f * 1024f * 1024f));
    }

    private static String fmtUptime(long sec) {
        if (sec <= 0) return "--";
        long d = sec / 86400;
        long h = (sec % 86400) / 3600;
        long m = (sec % 3600) / 60;
        if (d > 0) return d + "D " + h + "H";
        if (h > 0) return h + "H " + m + "M";
        return m + "M";
    }

    private void stepAnimations(float dt) {
        float kSlow = 1f - (float) Math.exp(-dt * 6.8f);
        float kFast = 1f - (float) Math.exp(-dt * 20f);
        float kDrop = dt * 0.45f;

        float tCpu, tGpu, tIgpu, tRam, tRmsL, tRmsR, tPeakL, tPeakR, tVol;
        float f1Rpm = 0f, f2Rpm = 0f;
        synchronized (state) {
            tCpu = state.cpuUtil;
            tGpu = state.hasGpu ? state.gpuUtil : state.igpuUtil;
            tIgpu = state.igpuUtil;
            tRam = state.ramPct;
            tRmsL = state.muted ? 0f : state.rmsL;
            tRmsR = state.muted ? 0f : state.rmsR;
            tPeakL = state.muted ? 0f : state.peakL;
            tPeakR = state.muted ? 0f : state.peakR;
            tVol = state.volume;

            for (int i = 0; i < TelemetryState.NUM_BANDS; i++) {
                float target = state.muted ? 0f : state.bands[i];
                if (target >= dispBands[i]) {
                    dispBands[i] += (target - dispBands[i]) * Math.min(1f, dt * 30f);
                } else {
                    dispBands[i] += (target - dispBands[i]) * Math.min(1f, dt * 12f);
                }
                if (dispBands[i] >= peakBands[i]) {
                    peakBands[i] = dispBands[i];
                    peakHoldTimers[i] = 0.28f;
                } else {
                    if (peakHoldTimers[i] > 0f) {
                        peakHoldTimers[i] -= dt;
                    } else {
                        peakBands[i] = Math.max(dispBands[i], peakBands[i] - kDrop);
                    }
                }
            }

            int nc = Math.min(dispCores.length, state.cpuCores.length);
            for (int i = 0; i < nc; i++) {
                dispCores[i] += (state.cpuCores[i] - dispCores[i]) * kSlow;
            }
            if (state.fans.size() >= 1) f1Rpm = state.fans.get(0).rpm;
            if (state.fans.size() >= 2) f2Rpm = state.fans.get(1).rpm;
        }

        dispCpu += (tCpu - dispCpu) * kSlow;
        dispGpu += (tGpu - dispGpu) * kSlow;
        dispIgpu += (tIgpu - dispIgpu) * kSlow;
        dispRam += (tRam - dispRam) * kSlow;
        dispRmsL += (tRmsL - dispRmsL) * kFast;
        dispRmsR += (tRmsR - dispRmsR) * kFast;
        dispPeakL = tPeakL > dispPeakL ? tPeakL : Math.max(tPeakL, dispPeakL - dt * 0.45f);
        dispPeakR = tPeakR > dispPeakR ? tPeakR : Math.max(tPeakR, dispPeakR - dt * 0.45f);
        dispVol += (tVol - dispVol) * (draggingVolume ? 0.85f : kFast);

        fanAngle1 = (fanAngle1 + dt * (f1Rpm / 60f) * 3.5f) % 360f;
        fanAngle2 = (fanAngle2 + dt * (f2Rpm / 60f) * 3.5f) % 360f;
        scanPhase = (scanPhase + dt * 0.72f) % 1f;
        pulsePhase = (pulsePhase + dt * 1.4f) % 1f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        long nowNs = System.nanoTime();
        float dt = lastFrameNs == 0L ? 0.016f : Math.min(0.08f, (nowNs - lastFrameNs) / 1e9f);
        lastFrameNs = nowNs;
        stepAnimations(dt);

        long sec = System.currentTimeMillis() / 1000L;
        if (sec != lastClockSec) {
            lastClockSec = sec;
            nowDate.setTime(sec * 1000L);
            cachedClock = clockFmt.format(nowDate);
        }

        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            postInvalidateOnAnimation();
            return;
        }
        float u = u(w, h);
        boolean landscape = w >= h;

        // Pure Nothing OS background + subtle architectural dot grid
        canvas.drawColor(theme.bg);
        drawBgDotGrid(canvas, w, h, 26f * u, 1.35f * u);

        float pad = 16f * u;
        float gap = 12f * u;
        float topH = 56f * u;
        float stripH = 34f * u;

        drawTopBar(canvas, pad, pad * 0.65f, w - pad * 2, topH, u);

        float bodyTop = pad * 0.65f + topH + gap;
        float bodyBottom = h - pad * 0.6f - stripH - gap;
        float bodyH = Math.max(100f, bodyBottom - bodyTop);

        synchronized (state) {
            if (landscape) {
                float telemetryH = bodyH * 0.54f;
                float audioTop = bodyTop + telemetryH + gap;
                float audioH = bodyH - telemetryH - gap;

                float cardW = (w - pad * 2 - gap * 2) / 3f;
                drawCpuCard(canvas, pad, bodyTop, cardW, telemetryH, u);
                drawGpuCard(canvas, pad + cardW + gap, bodyTop, cardW, telemetryH, u);
                drawSysCard(canvas, pad + (cardW + gap) * 2, bodyTop, cardW, telemetryH, u);

                drawAudioDeck(canvas, pad, audioTop, w - pad * 2, audioH, u, true);
            } else {
                float row1H = bodyH * 0.28f;
                float row2H = bodyH * 0.27f;
                float audioH = bodyH - row1H - row2H - gap * 2;
                float halfW = (w - pad * 2 - gap) / 2f;

                drawCpuCard(canvas, pad, bodyTop, halfW, row1H, u);
                drawGpuCard(canvas, pad + halfW + gap, bodyTop, halfW, row1H, u);
                drawSysCard(canvas, pad, bodyTop + row1H + gap, w - pad * 2, row2H, u);
                drawAudioDeck(canvas, pad, bodyTop + row1H + row2H + gap * 2, w - pad * 2, audioH, u, false);
            }

            drawBottomStrip(canvas, pad, h - pad * 0.6f - stripH, w - pad * 2, stripH, u);
        }

        if (!state.hasEverConnected && overlayVisible) {
            drawDiscoveryOverlay(canvas, w, h, u);
        }

        postInvalidateOnAnimation();
    }

    // -----------------------------------------------------------------------
    // Nothing OS Primitives
    // -----------------------------------------------------------------------

    private void drawBgDotGrid(Canvas c, int w, int h, float step, float r) {
        pGridDot.setColor(withAlpha(theme.isLight ? Color.BLACK : Color.WHITE, theme.isLight ? 16 : 18));
        for (float y = step * 0.5f; y < h; y += step) {
            for (float x = step * 0.5f; x < w; x += step) {
                c.drawCircle(x, y, r, pGridDot);
            }
        }
    }

    private void drawCard(Canvas c, float x, float y, float w, float h, float r) {
        rTmp.set(x, y, x + w, y + h);
        pFill.setColor(theme.card);
        c.drawRoundRect(rTmp, r, r, pFill);

        pStroke.setStrokeWidth(1.1f * (r / 20f));
        pStroke.setColor(theme.border);
        c.drawRoundRect(rTmp, r, r, pStroke);
    }

    private void drawPill(Canvas c, float x, float y, float w, float h, int bg, int border, float strokeW) {
        rTmp.set(x, y, x + w, y + h);
        pFill.setColor(bg);
        c.drawRoundRect(rTmp, h * 0.5f, h * 0.5f, pFill);
        if (border != 0) {
            pStroke.setStrokeWidth(strokeW);
            pStroke.setColor(border);
            c.drawRoundRect(rTmp, h * 0.5f, h * 0.5f, pStroke);
        }
    }

    private void drawTextCenteredY(Canvas c, String text, float x, float cy, Paint p) {
        Paint.FontMetrics fm = p.getFontMetrics();
        float baseline = cy - (fm.ascent + fm.descent) * 0.5f;
        c.drawText(text, x, baseline, p);
    }

    private void drawBadge(Canvas c, float rightX, float cy, String label, int fg, boolean solidRed, float textSize, float u) {
        pDotSmall.setTextSize(textSize);
        float tw = pDotSmall.measureText(label);
        float bw = tw + 18f * u;
        float bh = textSize + 10f * u;
        int bg = solidRed ? theme.accentC : withAlpha(theme.dotOff, 180);
        int bdr = solidRed ? theme.accentC : theme.border;
        drawPill(c, rightX - bw, cy - bh * 0.5f, bw, bh, bg, bdr, 1.0f * u);
        pDotSmall.setColor(solidRed ? Color.WHITE : fg);
        pDotSmall.setTextAlign(Paint.Align.CENTER);
        drawTextCenteredY(c, label, rightX - bw * 0.5f, cy, pDotSmall);
        pDotSmall.setTextAlign(Paint.Align.LEFT);
    }

    /** Signature Nothing OS dot-matrix card header label: tiny red/white square + NDot title. */
    private void drawSectionTitle(Canvas c, String title, float x, float cy, boolean redDot, float u) {
        pFill.setColor(redDot ? theme.accentC : theme.accentA);
        c.drawCircle(x + 3.5f * u, cy, 3.2f * u, pFill);
        pDotSmall.setTextSize(14f * u);
        pDotSmall.setColor(theme.textPrimary);
        pDotSmall.setTextAlign(Paint.Align.LEFT);
        drawTextCenteredY(c, title, x + 13f * u, cy, pDotSmall);
    }

    // -----------------------------------------------------------------------
    // Top Status Bar
    // -----------------------------------------------------------------------

    private void drawTopBar(Canvas c, float x, float y, float w, float h, float u) {
        drawCard(c, x, y, w, h, 20f * u);
        float cy = y + h * 0.5f;
        float cx = x + 18f * u;

        // Iconic Nothing red dot pulse + VOLTHUD in circular dot-matrix font
        float pulseR = (4.8f + (state.connected ? (float) Math.sin(pulsePhase * Math.PI * 2) * 1.1f : 0f)) * u;
        pFill.setColor(state.connected ? theme.accentC : theme.textMuted);
        c.drawCircle(cx + 4f * u, cy, pulseR, pFill);
        cx += 18f * u;

        pDot.setTextSize(23f * u);
        pDot.setColor(theme.textPrimary);
        pDot.setTextAlign(Paint.Align.LEFT);
        drawTextCenteredY(c, "VOLTHUD", cx, cy, pDot);
        cx += pDot.measureText("VOLTHUD") + 16f * u;

        // Hairline divider
        pStroke.setColor(theme.border);
        pStroke.setStrokeWidth(1.1f * u);
        c.drawLine(cx, cy - 12f * u, cx, cy + 12f * u, pStroke);
        cx += 14f * u;

        // Hostname & IP in crisp Swiss monospace
        String hostLabel = state.host.toUpperCase(Locale.US);
        pTech.setTextSize(12.5f * u);
        pTech.setColor(theme.textPrimary);
        drawTextCenteredY(c, hostLabel, cx, cy - 7f * u, pTech);

        String sub = (state.lanIp.isEmpty() ? state.targetHost : state.lanIp)
            + (state.kernel.isEmpty() ? "" : " // " + state.osName.toUpperCase(Locale.US));
        pTech.setTextSize(9.5f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, sub, cx, cy + 9f * u, pTech);

        // Right-side controls
        float rx = x + w - 12f * u;
        float btnSz = 34f * u;

        // Fullscreen icon button
        hbFullscreen.set(rx - btnSz, cy - btnSz * 0.5f, rx, cy + btnSz * 0.5f);
        drawPill(c, hbFullscreen.left, hbFullscreen.top, btnSz, btnSz, theme.cardAlt, theme.border, 1f * u);
        drawFullscreenIcon(c, hbFullscreen.centerX(), hbFullscreen.centerY(), 7.5f * u, u);
        rx -= btnSz + 8f * u;

        // Settings gear button
        hbSettings.set(rx - btnSz, cy - btnSz * 0.5f, rx, cy + btnSz * 0.5f);
        drawPill(c, hbSettings.left, hbSettings.top, btnSz, btnSz, theme.cardAlt, theme.border, 1f * u);
        drawGearIcon(c, hbSettings.centerX(), hbSettings.centerY(), 7.5f * u, u);
        rx -= btnSz + 8f * u;

        // Theme swatch button (half white / half Nothing red dots)
        hbTheme.set(rx - btnSz, cy - btnSz * 0.5f, rx, cy + btnSz * 0.5f);
        drawPill(c, hbTheme.left, hbTheme.top, btnSz, btnSz, theme.cardAlt, theme.border, 1f * u);
        pFill.setColor(theme.accentA);
        c.drawCircle(hbTheme.centerX() - 4f * u, hbTheme.centerY(), 4.2f * u, pFill);
        pFill.setColor(theme.accentC);
        c.drawCircle(hbTheme.centerX() + 4f * u, hbTheme.centerY(), 4.2f * u, pFill);
        rx -= btnSz + 14f * u;

        // Clock in Dot Matrix font!
        pDot.setTextSize(19f * u);
        pDot.setColor(theme.textPrimary);
        pDot.setTextAlign(Paint.Align.RIGHT);
        drawTextCenteredY(c, cachedClock, rx, cy, pDot);
        rx -= pDot.measureText(cachedClock) + 14f * u;

        // Uptime (landscape / wide)
        if (w > 640f * u) {
            String up = "UP " + fmtUptime(state.uptimeSec);
            pTech.setTextSize(10f * u);
            pTech.setColor(theme.textMuted);
            drawTextCenteredY(c, up, rx, cy, pTech);
            rx -= pTech.measureText(up) + 14f * u;
        }

        // Battery pill
        if (state.hasBat) {
            String btxt = (state.batPlugged ? "+ " : "") + state.batPct + "%";
            boolean low = state.batPct <= 20 && !state.batPlugged;
            pDotSmall.setTextSize(12.5f * u);
            float bw = pDotSmall.measureText(btxt) + 18f * u;
            float bh = 26f * u;
            drawPill(c, rx - bw, cy - bh * 0.5f, bw, bh,
                low ? theme.accentC : theme.cardAlt,
                low ? theme.accentC : theme.border, 1f * u);
            pDotSmall.setColor(low ? Color.WHITE : theme.textPrimary);
            pDotSmall.setTextAlign(Paint.Align.CENTER);
            drawTextCenteredY(c, btxt, rx - bw * 0.5f, cy, pDotSmall);
            rx -= bw + 10f * u;
        }

        // Live connection pill (solid Nothing Red dot when LIVE!)
        String st = state.connected
            ? "LIVE" + (state.latencyMs >= 0 ? " " + state.latencyMs + "MS" : "")
            : state.statusText;
        pDotSmall.setTextSize(12f * u);
        float sw = pDotSmall.measureText(st) + 32f * u;
        float sh = 26f * u;
        hbStatus.set(rx - sw, cy - sh * 0.5f, rx, cy + sh * 0.5f);
        drawPill(c, hbStatus.left, hbStatus.top, sw, sh,
            state.connected ? theme.cardAlt : theme.accentC,
            state.connected ? theme.border : theme.accentC, 1f * u);
        pFill.setColor(state.connected ? theme.accentC : Color.WHITE);
        c.drawCircle(hbStatus.left + 12f * u, cy, 3.8f * u, pFill);
        pDotSmall.setColor(state.connected ? theme.textPrimary : Color.WHITE);
        pDotSmall.setTextAlign(Paint.Align.LEFT);
        drawTextCenteredY(c, st, hbStatus.left + 21f * u, cy, pDotSmall);
    }

    private void drawGearIcon(Canvas c, float cx, float cy, float r, float u) {
        pStroke.setColor(theme.textPrimary);
        pStroke.setStrokeWidth(1.8f * u);
        c.drawCircle(cx, cy, r * 0.58f, pStroke);
        pFill.setColor(theme.textPrimary);
        for (int i = 0; i < 6; i++) {
            double ang = Math.toRadians(i * 60);
            c.drawCircle(cx + (float) Math.cos(ang) * r * 0.92f, cy + (float) Math.sin(ang) * r * 0.92f, 1.4f * u, pFill);
        }
    }

    private void drawFullscreenIcon(Canvas c, float cx, float cy, float r, float u) {
        pStroke.setColor(theme.textPrimary);
        pStroke.setStrokeWidth(1.7f * u);
        float l = r * 0.48f;
        c.drawLine(cx - r, cy - r, cx - r + l, cy - r, pStroke);
        c.drawLine(cx - r, cy - r, cx - r, cy - r + l, pStroke);
        c.drawLine(cx + r, cy - r, cx + r - l, cy - r, pStroke);
        c.drawLine(cx + r, cy - r, cx + r, cy - r + l, pStroke);
        c.drawLine(cx - r, cy + r, cx - r + l, cy + r, pStroke);
        c.drawLine(cx - r, cy + r, cx - r, cy + r - l, pStroke);
        c.drawLine(cx + r, cy + r, cx + r - l, cy + r, pStroke);
        c.drawLine(cx + r, cy + r, cx + r, cy + r - l, pStroke);
    }

    // -----------------------------------------------------------------------
    // ICONIC Nothing OS Dot-Matrix Circular Gauge
    // -----------------------------------------------------------------------

    private void drawDotMatrixGauge(
            Canvas c, float cx, float cy, float radius,
            float pct, boolean isHot,
            String valueStr, String subStr, float u) {
        int totalDots = 33;
        int activeDots = Math.round(Math.max(0f, Math.min(1f, pct / 100f)) * totalDots);
        float dotR = Math.max(2.8f * u, radius * 0.068f);

        // Outer ring of discrete circular matrix dots
        for (int i = 0; i < totalDots; i++) {
            float t = i / (float) (totalDots - 1);
            double ang = Math.toRadians(135.0 + t * 270.0);
            float dx = cx + (float) Math.cos(ang) * radius;
            float dy = cy + (float) Math.sin(ang) * radius;

            boolean lit = i < activeDots;
            boolean redDot = lit && ((i == activeDots - 1 && (isHot || pct >= 80f)) || (t >= 0.80f));
            if (lit) {
                pFill.setColor(redDot ? theme.accentC : theme.accentA);
                c.drawCircle(dx, dy, redDot ? dotR * 1.15f : dotR, pFill);
            } else {
                pFill.setColor(theme.dotOff);
                c.drawCircle(dx, dy, dotR * 0.84f, pFill);
            }
        }

        // Subtle inner dashed ring
        pStroke.setColor(theme.border);
        pStroke.setStrokeWidth(1.0f * u);
        pStroke.setPathEffect(dashEffect);
        c.drawCircle(cx, cy, radius * 0.78f, pStroke);
        pStroke.setPathEffect(null);

        // Giant crisp dot-matrix % readout
        pDot.setTextAlign(Paint.Align.CENTER);
        pDot.setTextSize(radius * 0.56f);
        pDot.setColor(isHot && pct >= 88f ? theme.accentC : theme.textPrimary);
        drawTextCenteredY(c, valueStr, cx, cy - radius * 0.04f, pDot);

        pTech.setTextAlign(Paint.Align.CENTER);
        pTech.setTextSize(Math.max(9.5f * u, radius * 0.16f));
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, subStr, cx, cy + radius * 0.36f, pTech);
        pDot.setTextAlign(Paint.Align.LEFT);
        pTech.setTextAlign(Paint.Align.LEFT);
    }

    // -----------------------------------------------------------------------
    // Dotted Progress Bar (Nothing OS widget style)
    // -----------------------------------------------------------------------

    private void drawDottedBar(
            Canvas c, float x, float y, float w, float h,
            String leftLabel, String rightLabel, float frac, boolean redTail, float u) {
        frac = Math.max(0f, Math.min(1f, frac));
        pTech.setTextSize(9.8f * u);
        pTech.setColor(theme.textMuted);
        pTech.setTextAlign(Paint.Align.LEFT);
        drawTextCenteredY(c, leftLabel, x, y + 6f * u, pTech);

        pDotSmall.setTextSize(11.5f * u);
        pDotSmall.setColor(theme.textPrimary);
        pDotSmall.setTextAlign(Paint.Align.RIGHT);
        drawTextCenteredY(c, rightLabel, x + w, y + 6f * u, pDotSmall);
        pDotSmall.setTextAlign(Paint.Align.LEFT);

        float rowCy = y + Math.max(19f * u, h - 5f * u);
        float pitch = 9.5f * u;
        int nDots = Math.max(10, Math.round(w / pitch));
        float spacing = w / nDots;
        float dotR = Math.min(3.3f * u, spacing * 0.36f);
        int litCount = Math.round(frac * nDots);

        for (int i = 0; i < nDots; i++) {
            float dx = x + spacing * (i + 0.5f);
            boolean lit = i < litCount;
            boolean isRed = lit && redTail && (i / (float) nDots) >= 0.82f;
            pFill.setColor(lit ? (isRed ? theme.accentC : theme.accentA) : theme.dotOff);
            c.drawCircle(dx, rowCy, dotR, pFill);
        }
    }

    // -----------------------------------------------------------------------
    // Nothing OS Minimalist Hairline Sparkline
    // -----------------------------------------------------------------------

    private void drawSparkline(Canvas c, float x, float y, float w, float h, float[] hist, float maxVal, boolean useRed, float u) {
        rTmp.set(x, y, x + w, y + h);
        pFill.setColor(withAlpha(theme.dotOff, 65));
        c.drawRoundRect(rTmp, 10f * u, 10f * u, pFill);

        // Subtle dotted mid reference line
        pStroke.setColor(theme.border);
        pStroke.setStrokeWidth(1f * u);
        pStroke.setPathEffect(dashEffect);
        c.drawLine(x + 6f * u, y + h * 0.5f, x + w - 6f * u, y + h * 0.5f, pStroke);
        pStroke.setPathEffect(null);

        int count = state.histCount;
        if (count < 2) return;
        float denom = maxVal > 0f ? maxVal : 1f;
        int n = TelemetryState.HISTORY_LEN;
        int start = (state.histHead - count + n) % n;

        pathTmp.reset();
        float padV = 6f * u;
        float innerH = Math.max(4f, h - padV * 2f);
        float lastX = x, lastY = y + h * 0.5f;
        for (int i = 0; i < count; i++) {
            float val = Math.max(0f, Math.min(1f, hist[(start + i) % n] / denom));
            float px = x + w - ((count - 1 - i) / (float) (n - 1)) * w;
            float py = y + h - padV - val * innerH;
            if (i == 0) pathTmp.moveTo(px, py);
            else pathTmp.lineTo(px, py);
            lastX = px;
            lastY = py;
        }

        pStroke.setStrokeWidth(1.9f * u);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pStroke.setStrokeJoin(Paint.Join.ROUND);
        pStroke.setColor(useRed ? theme.accentC : theme.accentA);
        c.drawPath(pathTmp, pStroke);

        // Live endpoint dot
        pFill.setColor(theme.accentC);
        c.drawCircle(lastX, lastY, 3.2f * u, pFill);
    }

    // -----------------------------------------------------------------------
    // CPU Card
    // -----------------------------------------------------------------------

    private void drawCpuCard(Canvas c, float x, float y, float w, float h, float u) {
        drawCard(c, x, y, w, h, 22f * u);
        float p = 16f * u;
        float headerY = y + p + 9f * u;

        drawSectionTitle(c, "CPU", x + p, headerY, false, u);

        pTech.setTextSize(10f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, state.cpuName.toUpperCase(Locale.US), x + p + 62f * u, headerY, pTech);

        if (state.cpuTemp > 0f) {
            boolean hot = state.cpuTemp >= 84f;
            drawBadge(
                c, x + w - p, headerY,
                String.format(Locale.US, "%.0f°C", state.cpuTemp),
                theme.tempColor(state.cpuTemp), hot, 12.5f * u, u
            );
        }

        float coreH = Math.min(46f * u, h * 0.19f);
        float coreTop = y + h - p - coreH;
        float midTop = headerY + 20f * u;
        float midH = Math.max(60f * u, coreTop - midTop - 12f * u);

        float gaugeR = Math.min(w * 0.21f, midH * 0.46f);
        float gcx = x + p + gaugeR + 6f * u;
        float gcy = midTop + midH * 0.52f;
        drawDotMatrixGauge(
            c, gcx, gcy, gaugeR, dispCpu,
            state.cpuTemp >= 84f,
            String.format(Locale.US, "%.0f%%", dispCpu),
            String.format(Locale.US, "%.2f GHZ", state.cpuFreq),
            u
        );

        float rx = gcx + gaugeR + 18f * u;
        float rw = Math.max(40f * u, (x + w - p) - rx);

        pTech.setTextSize(9.5f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, "LOAD AVG", rx, midTop + 12f * u, pTech);
        pDotSmall.setTextSize(14f * u);
        pDotSmall.setColor(theme.textPrimary);
        drawTextCenteredY(c, String.format(Locale.US, "%.2f  %.2f", state.load1, state.load5), rx, midTop + 30f * u, pDotSmall);

        pTech.setTextSize(9.5f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, "THREADS / PROCS", rx, midTop + 52f * u, pTech);
        pDotSmall.setTextSize(14f * u);
        pDotSmall.setColor(theme.textPrimary);
        drawTextCenteredY(c, state.cpuCores.length + "T // " + state.procCount, rx, midTop + 70f * u, pDotSmall);

        float sparkY = midTop + Math.min(midH * 0.56f, 84f * u);
        float sparkH = Math.max(24f * u, (coreTop - 10f * u) - sparkY);
        drawSparkline(c, rx, sparkY, rw, sparkH, state.cpuHist, 100f, false, u);

        // Stacked dot-matrix per-core CPU bars
        int nCores = state.cpuCores.length;
        if (nCores > 0) {
            float barAreaH = coreH - 13f * u;
            int rows = 5;
            float rowPitch = barAreaH / rows;
            float colPitch = (w - p * 2) / nCores;
            float dotR = Math.min(2.7f * u, Math.min(rowPitch, colPitch) * 0.36f);

            for (int i = 0; i < nCores; i++) {
                float cx = x + p + colPitch * (i + 0.5f);
                int litRows = Math.round(Math.max(0f, Math.min(1f, dispCores[i] / 100f)) * rows);
                for (int r = 0; r < rows; r++) {
                    float dy = coreTop + barAreaH - rowPitch * (r + 0.5f);
                    boolean lit = r < litRows;
                    boolean red = lit && r == rows - 1;
                    pFill.setColor(lit ? (red ? theme.accentC : theme.accentA) : theme.dotOff);
                    c.drawCircle(cx, dy, dotR, pFill);
                }
            }
            pTech.setTextSize(8.8f * u);
            pTech.setColor(theme.textMuted);
            drawTextCenteredY(c, "PER-CORE MATRIX (" + nCores + " THREADS)", x + p, coreTop + barAreaH + 9f * u, pTech);
        }
    }

    // -----------------------------------------------------------------------
    // GPU Card (NVIDIA dGPU + AMD iGPU)
    // -----------------------------------------------------------------------

    private void drawGpuCard(Canvas c, float x, float y, float w, float h, float u) {
        drawCard(c, x, y, w, h, 22f * u);
        float p = 16f * u;
        float headerY = y + p + 9f * u;

        drawSectionTitle(c, "GPU", x + p, headerY, true, u);

        String gName = state.hasGpu ? state.gpuName : (state.hasIgpu ? state.igpuName : "NO GPU");
        pTech.setTextSize(10f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, gName.toUpperCase(Locale.US), x + p + 62f * u, headerY, pTech);

        float gTemp = state.hasGpu ? state.gpuTemp : state.igpuTemp;
        if (gTemp > 0f) {
            drawBadge(
                c, x + w - p, headerY,
                String.format(Locale.US, "%.0f°C", gTemp),
                theme.tempColor(gTemp), gTemp >= 84f, 12.5f * u, u
            );
        }

        float botH = state.hasIgpu && state.hasGpu ? 60f * u : 32f * u;
        float botTop = y + h - p - botH;
        float midTop = headerY + 20f * u;
        float midH = Math.max(60f * u, botTop - midTop - 10f * u);

        float gaugeR = Math.min(w * 0.21f, midH * 0.46f);
        float gcx = x + p + gaugeR + 6f * u;
        float gcy = midTop + midH * 0.52f;
        float gPower = state.hasGpu ? state.gpuPower : state.igpuPower;
        drawDotMatrixGauge(
            c, gcx, gcy, gaugeR, dispGpu,
            gTemp >= 84f,
            String.format(Locale.US, "%.0f%%", dispGpu),
            gPower > 0f ? String.format(Locale.US, "%.0f W", gPower) : "GPU",
            u
        );

        float rx = gcx + gaugeR + 18f * u;
        float rw = Math.max(40f * u, (x + w - p) - rx);
        float gClk = state.hasGpu ? state.gpuClock : state.igpuClock;

        pTech.setTextSize(9.5f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, "CORE / MEM CLK", rx, midTop + 12f * u, pTech);
        pDotSmall.setTextSize(14f * u);
        pDotSmall.setColor(theme.textPrimary);
        String clkTxt = state.gpuMemClock > 0f
            ? String.format(Locale.US, "%.0f/%.0f", gClk, state.gpuMemClock)
            : String.format(Locale.US, "%.0f MHZ", gClk);
        drawTextCenteredY(c, clkTxt, rx, midTop + 30f * u, pDotSmall);

        pTech.setTextSize(9.5f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, "VRAM ALLOC", rx, midTop + 52f * u, pTech);
        float vUsedG = state.gpuVramUsed / 1024f;
        float vTotG = state.gpuVramTotal / 1024f;
        pDotSmall.setTextSize(14f * u);
        pDotSmall.setColor(theme.textPrimary);
        drawTextCenteredY(c, vTotG > 0f ? String.format(Locale.US, "%.1f/%.1f GB", vUsedG, vTotG) : "--", rx, midTop + 70f * u, pDotSmall);

        float sparkY = midTop + Math.min(midH * 0.56f, 84f * u);
        float sparkH = Math.max(24f * u, (botTop - 10f * u) - sparkY);
        drawSparkline(c, rx, sparkY, rw, sparkH, state.gpuHist, 100f, dispGpu >= 90f, u);

        float vPct = state.gpuVramTotal > 0f ? (state.gpuVramUsed / state.gpuVramTotal) : 0f;
        drawDottedBar(
            c, x + p, botTop, w - p * 2, 24f * u,
            "VRAM",
            state.gpuVramTotal > 0f ? String.format(Locale.US, "%.0f%%  %.1f/%.1fG", vPct * 100f, vUsedG, vTotG) : "N/A",
            vPct, true, u
        );

        if (state.hasGpu && state.hasIgpu) {
            drawDottedBar(
                c, x + p, botTop + 31f * u, w - p * 2, 24f * u,
                "IGPU",
                String.format(Locale.US, "%.0f%%  %.0f°  %.0fW", dispIgpu, state.igpuTemp, state.igpuPower),
                dispIgpu / 100f, false, u
            );
        }
    }

    // -----------------------------------------------------------------------
    // Memory, Fans, Thermals, Disk & Network Card
    // -----------------------------------------------------------------------

    private void drawSysCard(Canvas c, float x, float y, float w, float h, float u) {
        drawCard(c, x, y, w, h, 22f * u);
        float p = 16f * u;
        float cy = y + p + 9f * u;

        drawSectionTitle(c, "SYSTEM", x + p, cy, false, u);

        float tr = x + w - p;
        if (state.nvmeTemp > 0f) {
            String lbl = String.format(Locale.US, "SSD %.0f°", state.nvmeTemp);
            drawBadge(c, tr, cy, lbl, theme.tempColor(state.nvmeTemp), state.nvmeTemp >= 78f, 10.5f * u, u);
            pDotSmall.setTextSize(10.5f * u);
            tr -= pDotSmall.measureText(lbl) + 24f * u;
        }
        if (state.ramTemp > 0f) {
            String lbl = String.format(Locale.US, "RAM %.0f°", state.ramTemp);
            drawBadge(c, tr, cy, lbl, theme.tempColor(state.ramTemp), state.ramTemp >= 78f, 10.5f * u, u);
        }

        float rowY = cy + 20f * u;
        float innerW = w - p * 2;

        drawDottedBar(
            c, x + p, rowY, innerW, 25f * u,
            "RAM",
            String.format(Locale.US, "%.0f%%  %.1f/%.1fG", dispRam, state.ramUsed, state.ramTotal),
            dispRam / 100f, true, u
        );
        rowY += 34f * u;

        drawDottedBar(
            c, x + p, rowY, innerW, 25f * u,
            String.format(Locale.US, "DISK R%.0f/W%.0f MB/S", state.diskReadMb, state.diskWriteMb),
            String.format(Locale.US, "%.0f%%  %.0f/%.0fG", state.diskPct, state.diskUsed, state.diskTotal),
            state.diskPct / 100f, true, u
        );
        rowY += 36f * u;

        // Fans row
        float fanH = Math.min(46f * u, (y + h - p - rowY) * 0.44f);
        if (!state.fans.isEmpty() && fanH >= 28f * u) {
            int nFans = Math.min(2, state.fans.size());
            float fg = 10f * u;
            float fw = (innerW - fg * (nFans - 1)) / nFans;
            for (int i = 0; i < nFans; i++) {
                TelemetryState.FanInfo fi = state.fans.get(i);
                float fx = x + p + i * (fw + fg);
                rTmp.set(fx, rowY, fx + fw, rowY + fanH);
                pFill.setColor(theme.cardAlt);
                c.drawRoundRect(rTmp, 14f * u, 14f * u, pFill);
                pStroke.setColor(theme.border);
                pStroke.setStrokeWidth(1f * u);
                c.drawRoundRect(rTmp, 14f * u, 14f * u, pStroke);

                float ang = i == 0 ? fanAngle1 : fanAngle2;
                float iconR = Math.min(13f * u, fanH * 0.31f);
                drawFanIcon(c, fx + iconR + 11f * u, rowY + fanH * 0.5f, iconR, ang, fi.rpm > 0 ? theme.accentA : theme.textMuted);

                float tx = fx + iconR * 2f + 22f * u;
                pTech.setTextSize(8.8f * u);
                pTech.setColor(theme.textMuted);
                drawTextCenteredY(c, fi.label, tx, rowY + fanH * 0.31f, pTech);

                pDotSmall.setTextSize(14f * u);
                pDotSmall.setColor(theme.textPrimary);
                drawTextCenteredY(c, fi.rpm + " RPM", tx, rowY + fanH * 0.68f, pDotSmall);
            }
            rowY += fanH + 10f * u;
        }

        // Network block
        float netH = Math.max(38f * u, y + h - p - rowY);
        float netTop = rowY;
        pTech.setTextSize(9.5f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, "NET" + (state.netIface.isEmpty() ? "" : " // " + state.netIface.toUpperCase(Locale.US)), x + p, netTop + 7f * u, pTech);

        pDotSmall.setTextAlign(Paint.Align.RIGHT);
        pDotSmall.setTextSize(11f * u);
        String txTxt = "↑ " + fmtBytes(state.netTxBps);
        String rxTxt = "↓ " + fmtBytes(state.netRxBps);
        pDotSmall.setColor(theme.textMuted);
        drawTextCenteredY(c, txTxt, x + w - p, netTop + 7f * u, pDotSmall);
        float txW = pDotSmall.measureText(txTxt);
        pDotSmall.setColor(theme.accentA);
        drawTextCenteredY(c, rxTxt, x + w - p - txW - 14f * u, netTop + 7f * u, pDotSmall);
        pDotSmall.setTextAlign(Paint.Align.LEFT);

        float maxNet = 1024f * 50f;
        for (int i = 0; i < TelemetryState.HISTORY_LEN; i++) {
            if (state.netRxHist[i] > maxNet) maxNet = state.netRxHist[i];
            if (state.netTxHist[i] > maxNet) maxNet = state.netTxHist[i];
        }
        drawSparkline(c, x + p, netTop + 18f * u, innerW, Math.max(20f * u, netH - 18f * u), state.netRxHist, maxNet, false, u);
    }

    private void drawFanIcon(Canvas c, float cx, float cy, float r, float angleDeg, int color) {
        c.save();
        c.translate(cx, cy);
        c.rotate(angleDeg);
        pFill.setColor(theme.border);
        for (int i = 0; i < 8; i++) {
            double a = Math.toRadians(i * 45);
            c.drawCircle((float) Math.cos(a) * r, (float) Math.sin(a) * r, r * 0.11f, pFill);
        }
        pFill.setColor(color);
        for (int i = 0; i < 3; i++) {
            c.rotate(120f);
            rTmp2.set(-r * 0.22f, -r * 0.78f, r * 0.22f, -r * 0.18f);
            c.drawOval(rTmp2, pFill);
        }
        pFill.setColor(theme.accentC);
        c.drawCircle(0, 0, r * 0.20f, pFill);
        c.restore();
    }

    // -----------------------------------------------------------------------
    // SHOWSTOPPER: Nothing OS Glyph Dot-Matrix Audio Deck & Volume Control
    // -----------------------------------------------------------------------

    private void drawAudioDeck(Canvas c, float x, float y, float w, float h, float u, boolean sideBySide) {
        drawCard(c, x, y, w, h, 22f * u);
        float p = 18f * u;

        if (sideBySide) {
            float volW = Math.min(340f * u, w * 0.30f);
            float vizW = w - volW - p * 3;
            drawAudioVisualizer(c, x + p, y + p, vizW, h - p * 2, u);

            float divX = x + p + vizW + p * 0.5f;
            pStroke.setColor(theme.border);
            pStroke.setStrokeWidth(1.1f * u);
            pStroke.setPathEffect(dashEffect);
            c.drawLine(divX, y + p + 4f * u, divX, y + h - p - 4f * u, pStroke);
            pStroke.setPathEffect(null);

            drawVolumePanel(c, divX + p * 0.5f, y + p, volW, h - p * 2, u);
        } else {
            float volH = h * 0.40f;
            float vizH = h - volH - p * 3;
            drawAudioVisualizer(c, x + p, y + p, w - p * 2, vizH, u);
            drawVolumePanel(c, x + p, y + p * 2 + vizH, w - p * 2, volH, u);
        }
    }

    private void drawAudioVisualizer(Canvas c, float x, float y, float w, float h, float u) {
        float headerCy = y + 11f * u;
        String title = state.muted ? "AUDIO // MUTED" : "AUDIO MATRIX";
        drawSectionTitle(c, title, x, headerCy, state.muted || state.audioPlaying, u);

        // Active app pills
        pDotSmall.setTextSize(14f * u);
        float chipX = x + 22f * u + pDotSmall.measureText(title);
        float maxChipRight = x + w - 130f * u;
        pTech.setTextSize(9.5f * u);
        for (int i = 0; i < state.audioApps.size(); i++) {
            String app = state.audioApps.get(i).toUpperCase(Locale.US);
            float cw = pTech.measureText(app) + 16f * u;
            if (chipX + cw > maxChipRight) break;
            drawPill(c, chipX, headerCy - 10f * u, cw, 20f * u, theme.cardAlt, theme.border, 1f * u);
            pTech.setColor(theme.textPrimary);
            pTech.setTextAlign(Paint.Align.CENTER);
            drawTextCenteredY(c, app, chipX + cw * 0.5f, headerCy, pTech);
            pTech.setTextAlign(Paint.Align.LEFT);
            chipX += cw + 6f * u;
        }

        // Live dBFS dot-matrix readout top-right
        String dbTxt = state.muted ? "MUTE" : String.format(Locale.US, "%+.1f DB", state.db);
        pDotSmall.setTextSize(15f * u);
        pDotSmall.setColor(state.muted || state.db > -4f ? theme.accentC : theme.textPrimary);
        pDotSmall.setTextAlign(Paint.Align.RIGHT);
        drawTextCenteredY(c, dbTxt, x + w, headerCy, pDotSmall);
        pDotSmall.setTextAlign(Paint.Align.LEFT);

        // Sink / Now Playing subtitle
        float subY = headerCy + 19f * u;
        String subTxt = state.sinkName.toUpperCase(Locale.US);
        if (!state.mediaTitle.isEmpty()) {
            subTxt = "PLAYING: "
                + (state.mediaArtist.isEmpty() ? "" : state.mediaArtist + " — ")
                + state.mediaTitle + "   //   " + state.sinkName;
        }
        pTech.setTextSize(9.8f * u);
        pTech.setColor(theme.textMuted);
        drawTextCenteredY(c, subTxt, x, subY, pTech);

        // Stereo L/R Dot-Matrix VU meters at bottom
        float vuH = 34f * u;
        float vuTop = y + h - vuH;
        drawVuDotRow(c, x, vuTop + 5f * u, w, "L", dispRmsL, dispPeakL, u);
        drawVuDotRow(c, x, vuTop + 23f * u, w, "R", dispRmsR, dispPeakR, u);

        // Iconic 24-column DOT-MATRIX Spectrum Analyzer!
        float specTop = subY + 14f * u;
        float specBot = vuTop - 10f * u;
        float specH = Math.max(44f * u, specBot - specTop);
        int cols = TelemetryState.NUM_BANDS;
        int rows = 11;
        float colPitch = w / cols;
        float rowPitch = specH / rows;
        float dotR = Math.max(2.6f * u, Math.min(colPitch, rowPitch) * 0.34f);

        for (int i = 0; i < cols; i++) {
            float cx = x + colPitch * (i + 0.5f);
            float lvl = state.muted ? 0f : Math.max(0f, Math.min(1f, dispBands[i]));
            int litRows = Math.round(lvl * rows);
            int peakRow = Math.min(rows - 1, Math.round(Math.max(0f, Math.min(1f, peakBands[i])) * rows) - 1);

            for (int r = 0; r < rows; r++) {
                float cy = specBot - rowPitch * (r + 0.5f);
                boolean lit = r < litRows;
                boolean isPeak = !state.muted && peakRow >= 0 && r == peakRow && peakBands[i] > 0.05f;
                boolean redZone = r >= rows - 2;

                if (isPeak) {
                    pFill.setColor(theme.accentC);
                    c.drawCircle(cx, cy, dotR * 1.12f, pFill);
                } else if (lit) {
                    pFill.setColor(redZone ? theme.accentC : theme.accentA);
                    c.drawCircle(cx, cy, dotR, pFill);
                } else {
                    pFill.setColor(theme.dotOff);
                    c.drawCircle(cx, cy, dotR * 0.72f, pFill);
                }
            }
        }
    }

    private void drawVuDotRow(Canvas c, float x, float cy, float w, String ch, float rms, float peak, float u) {
        float labelW = 18f * u;
        pDotSmall.setTextSize(11.5f * u);
        pDotSmall.setColor(theme.textMuted);
        pDotSmall.setTextAlign(Paint.Align.LEFT);
        drawTextCenteredY(c, ch, x, cy, pDotSmall);

        float mx = x + labelW;
        float mw = w - labelW;
        int dots = 42;
        float spacing = mw / dots;
        float dotR = Math.min(3.8f * u, spacing * 0.36f);

        int litDots = Math.round(rms * dots);
        int peakDot = Math.round(peak * (dots - 1));

        for (int i = 0; i < dots; i++) {
            float dx = mx + spacing * (i + 0.5f);
            float f = i / (float) (dots - 1);
            boolean lit = i < litDots;
            boolean isPeak = peak > 0.04f && i == peakDot;
            boolean redZone = f >= 0.80f;

            if (isPeak) {
                pFill.setColor(theme.accentC);
                c.drawCircle(dx, cy, dotR * 1.15f, pFill);
            } else if (lit) {
                pFill.setColor(redZone ? theme.accentC : theme.accentA);
                c.drawCircle(dx, cy, dotR, pFill);
            } else {
                pFill.setColor(theme.dotOff);
                c.drawCircle(dx, cy, dotR * 0.72f, pFill);
            }
        }
    }

    private void drawVolumePanel(Canvas c, float x, float y, float w, float h, float u) {
        drawSectionTitle(c, "VOLUME", x, y + 11f * u, state.muted, u);

        String tag = state.muted ? "MUTED" : (state.volume > 100 ? "BOOST" : (state.audioPlaying ? "LIVE" : "IDLE"));
        drawBadge(c, x + w, y + 11f * u, tag, theme.textPrimary, state.muted || state.volume > 100, 10.5f * u, u);

        // Giant iconic NDot volume percentage readout
        float volPct = Math.max(0f, dispVol);
        float numY = y + h * 0.37f;
        pDot.setTextSize(Math.min(68f * u, h * 0.36f));
        pDot.setColor(state.muted ? theme.accentC : theme.textPrimary);
        pDot.setTextAlign(Paint.Align.CENTER);
        String vStr = state.muted ? "MUTE" : (Math.round(volPct) + "%");
        drawTextCenteredY(c, vStr, x + w * 0.5f, numY, pDot);
        pDot.setTextAlign(Paint.Align.LEFT);

        // Glyph-style dotted volume slider with Nothing Red circular thumb
        float slCy = y + h * 0.58f;
        float trackH = 12f * u;
        hbVolSlider.set(x, slCy - 26f * u, x + w, slCy + 26f * u);

        int slDots = 26;
        float slStep = w / slDots;
        float slDotR = Math.min(3.5f * u, slStep * 0.32f);
        float frac = Math.max(0f, Math.min(1f, volPct / 100f));
        int litDots = state.muted ? 0 : Math.round(frac * slDots);
        for (int i = 0; i < slDots; i++) {
            float dx = x + slStep * (i + 0.5f);
            pFill.setColor(i < litDots ? theme.accentA : theme.dotOff);
            c.drawCircle(dx, slCy, i < litDots ? slDotR : slDotR * 0.78f, pFill);
        }

        // Thumb knob: crisp stark outer ring + iconic Nothing Red core
        float knobX = x + Math.max(trackH, Math.min(w - trackH, w * frac));
        pFill.setColor(theme.accentA);
        c.drawCircle(knobX, slCy, 12.5f * u, pFill);
        pFill.setColor(theme.accentC);
        c.drawCircle(knobX, slCy, 6.2f * u, pFill);

        // Tactile -5 / MUTE / +5 dot-matrix pills
        float btnH = Math.min(44f * u, h * 0.25f);
        float btnY = y + h - btnH;
        float bgap = 10f * u;
        float bw = (w - bgap * 2) / 3f;

        hbVolMinus.set(x, btnY, x + bw, btnY + btnH);
        hbVolMute.set(x + bw + bgap, btnY, x + bw * 2 + bgap, btnY + btnH);
        hbVolPlus.set(x + (bw + bgap) * 2, btnY, x + w, btnY + btnH);

        drawTouchBtn(c, hbVolMinus, "-5", pressedBtn == 1, false, u);
        drawTouchBtn(c, hbVolMute, state.muted ? "UNMUTE" : "MUTE", pressedBtn == 2, state.muted, u);
        drawTouchBtn(c, hbVolPlus, "+5", pressedBtn == 3, false, u);
    }

    private void drawTouchBtn(Canvas c, RectF r, String label, boolean pressed, boolean redSolid, float u) {
        int bg = redSolid ? theme.accentC : (pressed ? theme.accentA : theme.cardAlt);
        int bdr = redSolid ? theme.accentC : (pressed ? theme.accentA : theme.border);
        int fg = redSolid ? Color.WHITE : (pressed ? theme.bg : theme.textPrimary);
        drawPill(c, r.left, r.top, r.width(), r.height(), bg, bdr, 1.1f * u);
        pDotSmall.setTextSize(14f * u);
        pDotSmall.setColor(fg);
        pDotSmall.setTextAlign(Paint.Align.CENTER);
        drawTextCenteredY(c, label, r.centerX(), r.centerY(), pDotSmall);
        pDotSmall.setTextAlign(Paint.Align.LEFT);
    }

    // -----------------------------------------------------------------------
    // Bottom Top-Processes Strip
    // -----------------------------------------------------------------------

    private void drawBottomStrip(Canvas c, float x, float y, float w, float h, float u) {
        drawCard(c, x, y, w, h, 17f * u);
        float cy = y + h * 0.5f;
        float cx = x + 16f * u;

        pDotSmall.setTextSize(11f * u);
        pDotSmall.setColor(theme.textMuted);
        drawTextCenteredY(c, "PROCS", cx, cy, pDotSmall);
        cx += pDotSmall.measureText("PROCS") + 16f * u;

        for (int i = 0; i < state.procs.size(); i++) {
            TelemetryState.ProcInfo pi = state.procs.get(i);
            String seg = pi.name.toUpperCase(Locale.US) + "  " + String.format(Locale.US, "%.0f%%", pi.cpu);
            pTech.setTextSize(10f * u);
            float sw = pTech.measureText(seg);
            if (cx + sw + 24f * u > x + w - 12f * u) break;

            pFill.setColor(i == 0 ? theme.accentC : theme.textMuted);
            c.drawCircle(cx + 3f * u, cy, 2.8f * u, pFill);
            pTech.setColor(i == 0 ? theme.textPrimary : theme.textMuted);
            drawTextCenteredY(c, seg, cx + 11f * u, cy, pTech);
            cx += sw + 26f * u;
        }
    }

    // -----------------------------------------------------------------------
    // Nothing OS Dotted Radar Discovery Overlay
    // -----------------------------------------------------------------------

    private void drawDiscoveryOverlay(Canvas c, int w, int h, float u) {
        pFill.setColor(withAlpha(theme.bg, 238));
        c.drawRect(0, 0, w, h, pFill);
        drawBgDotGrid(c, w, h, 26f * u, 1.4f * u);

        float cx = w * 0.5f;
        float cy = h * 0.40f;
        float maxR = Math.min(w, h) * 0.22f;

        // Concentric dotted radar rings
        for (int i = 0; i < 3; i++) {
            float ph = (scanPhase + i / 3f) % 1f;
            float rr = maxR * (0.22f + 0.78f * ph);
            int dots = 32;
            pFill.setColor(withAlpha(theme.accentA, (int) ((1f - ph) * 190)));
            for (int d = 0; d < dots; d++) {
                double a = (Math.PI * 2 * d) / dots;
                c.drawCircle(cx + (float) Math.cos(a) * rr, cy + (float) Math.sin(a) * rr, 2.2f * u, pFill);
            }
        }
        pFill.setColor(theme.accentC);
        c.drawCircle(cx, cy, 9f * u, pFill);

        pDot.setTextAlign(Paint.Align.CENTER);
        pDot.setTextSize(34f * u);
        pDot.setColor(theme.textPrimary);
        drawTextCenteredY(c, "VOLTHUD", cx, cy + maxR * 0.65f, pDot);

        pTech.setTextSize(12.5f * u);
        pTech.setTextAlign(Paint.Align.CENTER);
        pTech.setColor(theme.textMuted);
        String msg = state.targetHost.isEmpty()
            ? "SCANNING LAN FOR ARCH LINUX PC..."
            : "CONNECTING TO " + state.targetHost + ":" + state.targetPort;
        drawTextCenteredY(c, msg, cx, cy + maxR * 0.90f, pTech);
        pTech.setTextAlign(Paint.Align.LEFT);

        List<TelemetryState.DiscoveredHost> hosts = state.getDiscoveredSnapshot();
        discCount = Math.min(hosts.size(), hbDiscovered.length);
        float chipY = cy + maxR * 1.12f;
        pDotSmall.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < discCount; i++) {
            TelemetryState.DiscoveredHost dh = hosts.get(i);
            discIp[i] = dh.ip;
            discPort[i] = dh.port;
            float cw = 320f * u;
            float ch = 46f * u;
            hbDiscovered[i].set(cx - cw * 0.5f, chipY, cx + cw * 0.5f, chipY + ch);
            drawPill(c, hbDiscovered[i].left, hbDiscovered[i].top, cw, ch, theme.accentC, theme.accentC, 1.2f * u);
            pDotSmall.setTextSize(14f * u);
            pDotSmall.setColor(Color.WHITE);
            drawTextCenteredY(c, "CONNECT: " + dh.name.toUpperCase(Locale.US) + " (" + dh.ip + ")", cx, chipY + ch * 0.5f, pDotSmall);
            chipY += ch + 10f * u;
        }

        float mw = 240f * u;
        float mh = 44f * u;
        float my = Math.min(h - 70f * u, chipY + 14f * u);
        hbManualIp.set(cx - mw * 0.5f, my, cx + mw * 0.5f, my + mh);
        drawPill(c, hbManualIp.left, hbManualIp.top, mw, mh, theme.cardAlt, theme.accentA, 1.2f * u);
        pDotSmall.setTextSize(13.5f * u);
        pDotSmall.setColor(theme.accentA);
        drawTextCenteredY(c, "ENTER IP MANUALLY", cx, my + mh * 0.5f, pDotSmall);
        pDotSmall.setTextAlign(Paint.Align.LEFT);
        pDot.setTextAlign(Paint.Align.LEFT);
    }

    // -----------------------------------------------------------------------
    // Touch Handling
    // -----------------------------------------------------------------------

    private void handleVolumeTouch(float tx, boolean forceSend) {
        float w = Math.max(1f, hbVolSlider.width());
        float frac = (tx - hbVolSlider.left) / w;
        int vol = Math.round(Math.max(0f, Math.min(1f, frac)) * 100f);
        long now = System.currentTimeMillis();
        if (forceSend || now - lastVolSendMs >= 45L) {
            lastVolSendMs = now;
            if (callbacks != null) callbacks.onVolumeSet(vol);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float tx = event.getX();
        float ty = event.getY();
        int action = event.getActionMasked();

        if (!state.hasEverConnected && overlayVisible) {
            if (action == MotionEvent.ACTION_UP) {
                for (int i = 0; i < discCount; i++) {
                    if (hbDiscovered[i].contains(tx, ty)) {
                        if (callbacks != null) callbacks.onConnectDiscovered(discIp[i], discPort[i]);
                        return true;
                    }
                }
                if (hbManualIp.contains(tx, ty)) {
                    if (callbacks != null) callbacks.onOpenConnect();
                    return true;
                }
            }
            return true;
        }

        if (action == MotionEvent.ACTION_DOWN) {
            if (hbVolSlider.contains(tx, ty)) {
                draggingVolume = true;
                handleVolumeTouch(tx, true);
                return true;
            }
            if (hbVolMinus.contains(tx, ty)) { pressedBtn = 1; return true; }
            if (hbVolMute.contains(tx, ty)) { pressedBtn = 2; return true; }
            if (hbVolPlus.contains(tx, ty)) { pressedBtn = 3; return true; }
            return true;
        }

        if (action == MotionEvent.ACTION_MOVE) {
            if (draggingVolume) {
                handleVolumeTouch(tx, false);
                return true;
            }
            return true;
        }

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (draggingVolume) {
                handleVolumeTouch(tx, true);
                draggingVolume = false;
                return true;
            }
            int pb = pressedBtn;
            pressedBtn = 0;
            if (action == MotionEvent.ACTION_UP) {
                if (pb == 1 && hbVolMinus.contains(tx, ty)) {
                    if (callbacks != null) callbacks.onVolumeDelta(-5);
                } else if (pb == 2 && hbVolMute.contains(tx, ty)) {
                    if (callbacks != null) callbacks.onMuteToggle();
                } else if (pb == 3 && hbVolPlus.contains(tx, ty)) {
                    if (callbacks != null) callbacks.onVolumeDelta(5);
                } else if (hbTheme.contains(tx, ty)) {
                    if (callbacks != null) callbacks.onCycleTheme();
                } else if (hbSettings.contains(tx, ty)) {
                    if (callbacks != null) callbacks.onOpenSettings();
                } else if (hbFullscreen.contains(tx, ty)) {
                    if (callbacks != null) callbacks.onToggleFullscreen();
                } else if (hbStatus.contains(tx, ty)) {
                    if (callbacks != null) callbacks.onOpenConnect();
                }
            }
            return true;
        }
        return super.onTouchEvent(event);
    }
}
