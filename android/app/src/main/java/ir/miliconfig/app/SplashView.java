package ir.miliconfig.app;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * Fullscreen splash overlay (brand: bg #080F0B / lime #B7E34A / text #A6B3A2).
 *
 * Visuals: dark background, radial lime glow behind the center, a shield
 * outline drawn on over 1200ms (PathMeasure.getSegment, no repeat), a slowly
 * rotating ring (two lime arcs, 8s linear infinite), and 10 small lime
 * particles orbiting the center with varying radius/phase/speed and subtle
 * alpha.
 *
 * Progress is REAL: exactly five stages are mapped to fixed percentages
 * (10/30/55/75/90) and finish() raises it to 100 — no invented percentages,
 * no flashing. The only dynamic input beyond the stages is nudgeFromLoad(),
 * which carries the WebView's real page-load progress.
 */
public class SplashView extends View {

    private static final int COLOR_BG = 0xFF080F0B;
    private static final int COLOR_LIME = 0xFFB7E34A;
    private static final int COLOR_TRACK = 0xFF17251A;
    private static final int COLOR_TEXT = 0xFFA6B3A2;

    private static final long SHIELD_DRAW_MS = 1200;
    private static final long RING_PERIOD_MS = 8000;
    /** Stage 1..4 → 15/45/75/92 percent; finish → 100. */
    private static final int[] STAGE_PERCENT = {0, 15, 45, 75, 92, 95};

    private static final int PARTICLES = 10;
    private static final float[] PART_RADIUS = {0.62f, 0.70f, 0.76f, 0.84f, 0.92f, 0.66f,
            0.74f, 0.80f, 0.88f, 0.58f};
    private static final float[] PART_PHASE = {0.0f, 0.7f, 1.4f, 2.1f, 2.8f, 3.5f,
            4.2f, 4.9f, 5.6f, 6.1f};
    private static final float[] PART_SPEED = {0.55f, 0.42f, 0.68f, 0.38f, 0.50f, 0.61f,
            0.45f, 0.35f, 0.58f, 0.66f}; // rad/s, some reversed
    private static final float[] PART_SIZE = {2.2f, 1.8f, 2.6f, 1.6f, 2.0f, 2.4f,
            1.7f, 2.1f, 1.9f, 2.8f};
    private static final int[] PART_ALPHA = {150, 110, 170, 90, 130, 160, 100, 120, 140, 180};

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shieldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint particlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path shieldPath = new Path();
    private final Path shieldSegment = new Path();
    private PathMeasure shieldMeasure;
    private boolean pathReady;

    private final long startMs = SystemClock.elapsedRealtime();
    private ValueAnimator shieldAnim;   // 0→1 once over 1200ms
    private float shieldT = 0f;         // draw-on progress
    private int stage = 0;
    private float targetPercent = 0f;
    private float shownPercent = 0f;
    private String label = "";
    private boolean frameLoopRunning;

    public SplashView(Context c) {
        super(c);
        init();
    }

    public SplashView(Context c, AttributeSet attrs) {
        super(c, attrs);
        init();
    }

    private void init() {
        shieldPaint.setStyle(Paint.Style.STROKE);
        shieldPaint.setColor(COLOR_LIME);
        shieldPaint.setStrokeCap(Paint.Cap.ROUND);
        shieldPaint.setStrokeJoin(Paint.Join.ROUND);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(COLOR_LIME);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        ringPaint.setAlpha(190);

        particlePaint.setStyle(Paint.Style.FILL);
        particlePaint.setColor(COLOR_LIME);

        glowPaint.setStyle(Paint.Style.FILL);

        trackPaint.setStyle(Paint.Style.FILL);
        trackPaint.setColor(COLOR_TRACK);
        barPaint.setStyle(Paint.Style.FILL);
        barPaint.setColor(COLOR_LIME);

        textPaint.setColor(COLOR_TEXT);
        textPaint.setTextAlign(Paint.Align.CENTER);
    }

    // ---- API ----

    /** stage: 1..5 (see STAGE_PERCENT); label: status text. */
    public void setStage(int stage, String label) {
        int s = Math.max(1, Math.min(5, stage));
        this.stage = s;
        this.label = label == null ? "" : label;
        this.targetPercent = STAGE_PERCENT[s];
        startFrameLoop();
        startShieldAnimation();
        invalidate();
    }

    /** Real page-load progress from WebChromeClient.onProgress (0..100). */
    public void nudgeFromLoad(int pageProgress) {
        int v = Math.max(0, Math.min(99, pageProgress)); // 100 only via finish()
        if (v > targetPercent) {
            targetPercent = v;
            invalidate();
        }
    }

    /** Progress → 100% (called when the site has first-painted). */
    public void finishProgress() {
        targetPercent = 100f;
        invalidate();
    }

    /** Fade out over 250ms, then GONE + callback. */
    public void animateOut(final Runnable onDone) {
        if (getVisibility() != VISIBLE) {
            if (onDone != null) onDone.run();
            return;
        }
        frameLoopRunning = false;
        animate()
                .alpha(0f)
                .setDuration(250)
                .setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        setVisibility(GONE);
                        if (shieldAnim != null) shieldAnim.cancel();
                        if (onDone != null) onDone.run();
                    }
                })
                .start();
    }

    public boolean isShowing() {
        return getVisibility() == VISIBLE && getAlpha() > 0.5f;
    }

    // ---- animation driving ----

    private void startShieldAnimation() {
        if (shieldAnim != null) return;
        shieldAnim = ValueAnimator.ofFloat(0f, 1f);
        shieldAnim.setDuration(SHIELD_DRAW_MS);
        shieldAnim.setRepeatCount(0); // repeat none
        shieldAnim.addUpdateListener(a -> {
            shieldT = (float) a.getAnimatedValue();
        });
        shieldAnim.start();
    }

    private void startFrameLoop() {
        if (frameLoopRunning) return;
        frameLoopRunning = true;
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!frameLoopRunning) {
            canvas.drawColor(COLOR_BG);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        float d = getResources().getDisplayMetrics().density;
        int w = getWidth();
        int h = getHeight();
        canvas.drawColor(COLOR_BG);
        if (w <= 0 || h <= 0) {
            postInvalidateOnAnimation();
            return;
        }

        float cx = w / 2f;
        float cy = h / 2f - 60 * d; // center block slightly above middle
        float base = Math.min(w * 0.55f, h * 0.62f); // shield ≈55% of width (height-capped)
        float shieldW = base * 0.78f;
        float shieldH = shieldW * 1.16f;
        float ringR = shieldW * 0.86f;

        // radial lime glow behind the center
        glowPaint.setShader(new RadialGradient(cx, cy, ringR * 1.9f,
                new int[]{0x33B7E34A, 0x14B7E34A, 0x00080F0B},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, w, h, glowPaint);

        // rotating ring: two lime arcs, 8s linear infinite
        float ringAngle = ((now - startMs) % RING_PERIOD_MS) / (float) RING_PERIOD_MS * 360f;
        RectF ring = new RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
        ringPaint.setStrokeWidth(2.4f * d);
        canvas.drawArc(ring, ringAngle, 110f, false, ringPaint);
        ringPaint.setAlpha(110);
        canvas.drawArc(ring, ringAngle + 180f, 70f, false, ringPaint);
        ringPaint.setAlpha(190);

        // 10 orbiting particles (varying radius/phase/speed, subtle alpha)
        float tSec = (now - startMs) / 1000f;
        for (int i = 0; i < PARTICLES; i++) {
            float ang = PART_PHASE[i] + tSec * PART_SPEED[i] * (i % 2 == 0 ? 1f : -1f);
            float r = ringR * PART_RADIUS[i];
            float px = cx + (float) Math.cos(ang) * r;
            float py = cy + (float) Math.sin(ang) * r * 0.92f;
            particlePaint.setAlpha(PART_ALPHA[i]);
            canvas.drawCircle(px, py, PART_SIZE[i] * d, particlePaint);
        }

        // shield outline, drawn on over 1200ms via PathMeasure.getSegment
        buildShieldPath(cx, cy, shieldW, shieldH);
        shieldPaint.setStrokeWidth(3.2f * d);
        if (shieldMeasure != null && pathReady) {
            float len = shieldMeasure.getLength() * Math.max(0f, Math.min(1f, shieldT));
            shieldSegment.rewind();
            shieldMeasure.getSegment(0, len, shieldSegment, true);
            canvas.drawPath(shieldSegment, shieldPaint);
        }

        // status label + thin progress bar at the bottom (REAL percentages only)
        float barW = Math.min(w * 0.62f, 420 * d);
        float barH = 4 * d;
        float barX = cx - barW / 2f;
        float barY = h - 84 * d;
        textPaint.setTextSize(13.5f * d);
        canvas.drawText(label, cx, barY - 16 * d, textPaint);
        RectF track = new RectF(barX, barY, barX + barW, barY + barH);
        canvas.drawRoundRect(track, barH / 2f, barH / 2f, trackPaint);
        shownPercent += (targetPercent - shownPercent) * 0.16f; // smooth toward target
        if (Math.abs(targetPercent - shownPercent) < 0.4f) shownPercent = targetPercent;
        float fillW = barW * Math.max(0f, Math.min(100f, shownPercent)) / 100f;
        if (fillW >= barH) {
            RectF fill = new RectF(barX, barY, barX + fillW, barY + barH);
            canvas.drawRoundRect(fill, barH / 2f, barH / 2f, barPaint);
        }

        postInvalidateOnAnimation(); // next frame (ring/particles/progress)
    }

    /** Classic heraldic shield outline centered at (cx, cy). */
    private void buildShieldPath(float cx, float cy, float wS, float hS) {
        pathReady = true;
        float hw = wS / 2f;
        float top = cy - hS / 2f;
        float bot = cy + hS / 2f;
        shieldPath.rewind();
        shieldPath.moveTo(cx - hw, top);
        shieldPath.lineTo(cx + hw, top);
        // right side: slight outward curve, then sweep in to the bottom point
        shieldPath.cubicTo(cx + hw, top + 0.34f * hS,
                cx + hw * 0.82f, top + 0.66f * hS,
                cx, bot);
        // left side mirrored back up
        shieldPath.cubicTo(cx - hw * 0.82f, top + 0.66f * hS,
                cx - hw, top + 0.34f * hS,
                cx - hw, top);
        shieldPath.close();
        shieldMeasure = new PathMeasure(shieldPath, false);
    }
}
