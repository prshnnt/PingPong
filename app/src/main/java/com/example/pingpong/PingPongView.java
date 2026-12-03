package com.example.pingpong;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.View;

import java.util.Random;

public class PingPongView extends View implements Choreographer.FrameCallback {

    public interface GameListener {
        void onGameOver(boolean bottomWon, int bottomScore, int topScore, int longestRally, int totalHits);
        void onHapticFeedback(boolean strong);
    }

    public interface LanSyncCallback {
        void onHostStateReady(LanMultiplayerManager.StateSnapshot snapshot);
        void onLocalPaddleMoved(float normX);
        void onOnlineServeStarted(float angleDeg, boolean serveToMe);
        void onOnlineLocalPaddleHit(float normX, float normVx, float normVy, float normSpin, int rally);
        void onOnlineLocalMissed();
    }

    private static final int TRAIL_CAPACITY = 14;
    private static final int MAX_PARTICLES = 48;

    private static final int COLOR_BG_TOP = Color.parseColor("#0D172A");
    private static final int COLOR_BG_BOTTOM = Color.parseColor("#080E1B");
    private static final int COLOR_COURT_LINE = Color.parseColor("#243552");
    private static final int COLOR_P1 = Color.parseColor("#22D3EE");
    private static final int COLOR_P1_GLOW = Color.parseColor("#4422D3EE");
    private static final int COLOR_P2 = Color.parseColor("#FB7185");
    private static final int COLOR_P2_GLOW = Color.parseColor("#44FB7185");
    private static final int COLOR_BALL = Color.parseColor("#F8FAFC");
    private static final int COLOR_BALL_SPIN = Color.parseColor("#FBBF24");

    private final Random random = new Random();
    private GameListener listener;
    private LanSyncCallback lanSyncCallback;
    private SoundEngine soundEngine;

    private GameConfig.GameMode gameMode = GameConfig.GameMode.VS_AI;
    private GameConfig.Difficulty difficulty = GameConfig.Difficulty.MEDIUM;
    private int targetScore = 7;
    private GameConfig.GameState state = GameConfig.GameState.MENU;
    private String topPlayerLabel = "";
    private String bottomPlayerLabel = "";

    // Dimensions & court bounds
    private float viewW = 0f;
    private float viewH = 0f;
    private float density = 1f;
    private float courtLeft, courtTop, courtRight, courtBottom;
    private float courtMargin;

    // Paddles
    private float paddleW;
    private float paddleH;
    private float bottomPaddleX;
    private float bottomPaddleY;
    private float bottomPaddleVx;
    private float bottomTargetX;
    private float bottomHitPulse;

    private float topPaddleX;
    private float topPaddleY;
    private float topPaddleVx;
    private float topTargetX;
    private float topHitPulse;

    // Network sync state
    private boolean splitAuthorityOnline = false;
    private boolean splitAuthorityIsHost = false;
    private float pendingServeAngleDeg = 14f;
    private boolean waitingForOpponentReturn = false;
    private boolean waitingForHostServe = false;
    private float waitingOpponentTimer = 0f;
    private float waitingServeTimer = 0f;
    private volatile float remoteTopNormX = 0.5f;
    private volatile LanMultiplayerManager.StateSnapshot pendingClientSnapshot = null;
    private final LanMultiplayerManager.StateSnapshot hostOutSnapshot = new LanMultiplayerManager.StateSnapshot();
    private int hostFrameEventFlags = 0;
    private float lastSentLocalNormX = -1f;
    private boolean clientGameOverNotified = false;
    private boolean clientHasSyncedOnce = false;
    private float ballVisualErrX = 0f;
    private float ballVisualErrY = 0f;
    private float clientHitFxCooldown = 0f;
    private float clientWallFxCooldown = 0f;

    // Ball
    private float ballX;
    private float ballY;
    private float ballVx;
    private float ballVy;
    private float ballRadius;
    private float ballSpeed;
    private float baseBallSpeed;
    private float maxBallSpeed;
    private float ballSpin;

    // Serving state
    private float serveTimer;
    private boolean serveToBottom = true;

    // Scores & rally
    private int bottomScore;
    private int topScore;
    private int currentRally;
    private int longestRally;
    private int totalHits;

    // AI state
    private float aiAimOffset;
    private float aiErrorTimer;

    // Touch tracking (supports multi-touch for 2P)
    private int bottomPointerId = MotionEvent.INVALID_POINTER_ID;
    private int topPointerId = MotionEvent.INVALID_POINTER_ID;

    // Visual effects
    private final float[] trailX = new float[TRAIL_CAPACITY];
    private final float[] trailY = new float[TRAIL_CAPACITY];
    private int trailCount = 0;

    private final Particle[] particles = new Particle[MAX_PARTICLES];
    private float shakeIntensity = 0f;
    private float leftWallFlash = 0f;
    private float rightWallFlash = 0f;
    private float goalFlashAlpha = 0f;
    private int goalFlashColor = COLOR_P1;

    // Paints
    private final Paint bgPaint = new Paint();
    private final Paint courtBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paddlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ballPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint particlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wallFlashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint serveRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tempRect = new RectF();

    // Timing
    private long lastFrameNanos = 0L;
    private boolean running = false;

    private static final class Particle {
        float x, y, vx, vy;
        float life, maxLife, radius;
        int color;
        boolean active;
    }

    public PingPongView(Context context) {
        super(context);
        init(context);
    }

    public PingPongView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public PingPongView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        density = context.getResources().getDisplayMetrics().density;
        for (int i = 0; i < MAX_PARTICLES; i++) {
            particles[i] = new Particle();
        }

        courtBorderPaint.setStyle(Paint.Style.STROKE);
        courtBorderPaint.setColor(COLOR_COURT_LINE);
        courtBorderPaint.setStrokeWidth(2f * density);

        centerLinePaint.setStyle(Paint.Style.STROKE);
        centerLinePaint.setColor(COLOR_COURT_LINE);
        centerLinePaint.setStrokeWidth(2f * density);
        centerLinePaint.setPathEffect(new DashPathEffect(new float[]{10f * density, 10f * density}, 0f));

        scorePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        scorePaint.setTextAlign(Paint.Align.CENTER);

        labelPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setTextSize(12f * density);
        labelPaint.setLetterSpacing(0.14f);

        ballPaint.setStyle(Paint.Style.FILL);
        ballPaint.setColor(COLOR_BALL);

        trailPaint.setStyle(Paint.Style.FILL);
        particlePaint.setStyle(Paint.Style.FILL);

        wallFlashPaint.setStyle(Paint.Style.STROKE);
        wallFlashPaint.setStrokeWidth(4f * density);
        wallFlashPaint.setStrokeCap(Paint.Cap.ROUND);

        serveRingPaint.setStyle(Paint.Style.STROKE);
        serveRingPaint.setStrokeWidth(2.5f * density);
    }

    public void setGameListener(GameListener listener) {
        this.listener = listener;
    }

    public void setLanSyncCallback(LanSyncCallback callback) {
        this.lanSyncCallback = callback;
    }

    public void setSoundEngine(SoundEngine soundEngine) {
        this.soundEngine = soundEngine;
    }

    public void configure(GameConfig.GameMode mode, GameConfig.Difficulty diff, int targetPts) {
        this.gameMode = mode;
        this.difficulty = diff;
        this.targetScore = targetPts;
        if (mode == GameConfig.GameMode.VS_AI) {
            topPlayerLabel = "AI";
            bottomPlayerLabel = "YOU";
        } else if (mode == GameConfig.GameMode.TWO_PLAYER) {
            topPlayerLabel = "P2";
            bottomPlayerLabel = "P1";
        }
    }

    public void setPlayerLabels(String bottomLabel, String topLabel) {
        this.bottomPlayerLabel = bottomLabel != null ? bottomLabel.toUpperCase() : "";
        this.topPlayerLabel = topLabel != null ? topLabel.toUpperCase() : "";
    }

    public void setOnlineSplitAuthority(boolean enabled, boolean isHost) {
        this.splitAuthorityOnline = enabled;
        this.splitAuthorityIsHost = isHost;
    }

    public void onRemoteReadyReceived() {
        if (!splitAuthorityOnline || !splitAuthorityIsHost) return;
        // Re-send active serve once Client has subscribed to the room topic
        if (state == GameConfig.GameState.SERVING && lanSyncCallback != null) {
            lanSyncCallback.onOnlineServeStarted(pendingServeAngleDeg, serveToBottom);
        }
    }

    public void onRemoteServeReceived(float angleDeg, boolean serveTowardsMe) {
        if (!splitAuthorityOnline) return;
        waitingForHostServe = false;
        waitingForOpponentReturn = false;
        waitingOpponentTimer = 0f;
        waitingServeTimer = 0f;
        pendingServeAngleDeg = angleDeg;
        serveToBottom = serveTowardsMe;
        ballVisualErrX = 0f;
        ballVisualErrY = 0f;
        prepareServe();
        state = GameConfig.GameState.SERVING;
    }

    public void onRemoteHitReceived(float normX, float normVx, float normVy, float normSpin, int rally) {
        if (!splitAuthorityOnline) return;
        if (state == GameConfig.GameState.GAME_OVER || state == GameConfig.GameState.MENU) return;
        float courtW = Math.max(1f, courtRight - courtLeft);
        float courtH = Math.max(1f, courtBottom - courtTop);

        waitingForOpponentReturn = false;
        waitingForHostServe = false;
        waitingOpponentTimer = 0f;
        waitingServeTimer = 0f;
        state = GameConfig.GameState.PLAYING;

        // Align opponent top paddle visually with their hit position
        float hitX = courtLeft + normX * courtW;
        remoteTopNormX = Math.max(0f, Math.min(1f, normX));
        topTargetX = hitX;

        float prevVisX = ballX + ballVisualErrX;
        float prevVisY = ballY + ballVisualErrY;

        ballX = hitX;
        ballY = topPaddleY + paddleH * 0.5f + ballRadius + 0.5f;
        ballVx = normVx * courtW;
        ballVy = Math.abs(normVy * courtH);
        ballSpin = normSpin * viewW;
        ballSpeed = Math.max(baseBallSpeed, (float) Math.hypot(ballVx, ballVy));

        // Smoothly absorb any small visual gap at the far paddle
        float errX = prevVisX - ballX;
        float errY = prevVisY - ballY;
        if (Math.hypot(errX, errY) <= viewW * 0.22f) {
            ballVisualErrX = errX;
            ballVisualErrY = errY;
        } else {
            ballVisualErrX = 0f;
            ballVisualErrY = 0f;
        }

        currentRally = rally;
        totalHits++;
        if (currentRally > longestRally) longestRally = currentRally;

        topHitPulse = 1f;
        spawnSparks(ballX, ballY, COLOR_P2, 14, 0f);
        if (soundEngine != null) {
            soundEngine.playPaddleHit(false, Math.min(1f, currentRally * 0.08f));
        }
        if (listener != null) {
            listener.onHapticFeedback(false);
        }
    }

    public void onRemoteMissedReceived() {
        if (!splitAuthorityOnline) return;
        if (state == GameConfig.GameState.GAME_OVER || state == GameConfig.GameState.MENU) return;
        waitingForOpponentReturn = false;
        // Opponent missed on their side -> I scored!
        bottomScore++;
        goalFlashColor = COLOR_P1;
        goalFlashAlpha = 0.32f;
        shakeIntensity = 7f * density;
        spawnSparks(ballX, courtTop + 8f * density, COLOR_P1, 24, 0f);
        if (listener != null) {
            listener.onHapticFeedback(true);
        }
        finishOnlinePoint(true);
    }

    private void finishOnlinePoint(boolean bottomScored) {
        if (bottomScore >= targetScore || topScore >= targetScore) {
            state = GameConfig.GameState.GAME_OVER;
            boolean bottomWon = bottomScore > topScore;
            if (soundEngine != null) {
                if (bottomWon) {
                    soundEngine.playWin();
                } else {
                    soundEngine.playScore(false);
                }
            }
            if (listener != null) {
                listener.onGameOver(bottomWon, bottomScore, topScore, longestRally, totalHits);
            }
        } else {
            if (soundEngine != null) {
                soundEngine.playScore(bottomScored);
            }
            if (splitAuthorityIsHost) {
                startOnlineHostServe(!bottomScored);
            } else {
                // Wait briefly for Host's SERVE event
                waitingForHostServe = true;
                prepareServe();
                state = GameConfig.GameState.SERVING;
            }
        }
    }

    private void startOnlineHostServe(boolean towardsBottom) {
        serveToBottom = towardsBottom;
        pendingServeAngleDeg = pickRandomServeAngle();
        waitingForOpponentReturn = false;
        waitingForHostServe = false;
        prepareServe();
        state = GameConfig.GameState.SERVING;
        if (lanSyncCallback != null) {
            lanSyncCallback.onOnlineServeStarted(pendingServeAngleDeg, towardsBottom);
        }
    }

    private float pickRandomServeAngle() {
        float angleDeg = (random.nextFloat() * 44f - 22f);
        if (Math.abs(angleDeg) < 8f) {
            angleDeg = angleDeg < 0f ? -10f : 10f;
        }
        return angleDeg;
    }

    public void onRemotePaddleNormalized(float normX) {
        remoteTopNormX = Math.max(0f, Math.min(1f, normX));
    }

    public void onRemoteStateSnapshot(LanMultiplayerManager.StateSnapshot snapshot) {
        pendingClientSnapshot = snapshot;
    }

    public GameConfig.GameState getGameState() {
        return state;
    }

    public void startLoop() {
        if (!running) {
            running = true;
            lastFrameNanos = 0L;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    public void stopLoop() {
        running = false;
        Choreographer.getInstance().removeFrameCallback(this);
    }

    public void startNewMatch() {
        bottomScore = 0;
        topScore = 0;
        currentRally = 0;
        longestRally = 0;
        totalHits = 0;
        remoteTopNormX = 0.5f;
        pendingClientSnapshot = null;
        hostFrameEventFlags = 0;
        lastSentLocalNormX = -1f;
        clientGameOverNotified = false;
        clientHasSyncedOnce = false;
        ballVisualErrX = 0f;
        ballVisualErrY = 0f;
        clientHitFxCooldown = 0f;
        clientWallFxCooldown = 0f;
        waitingForOpponentReturn = false;
        waitingForHostServe = false;
        bottomPointerId = MotionEvent.INVALID_POINTER_ID;
        topPointerId = MotionEvent.INVALID_POINTER_ID;
        clearParticles();
        resetPaddlePositions();
        if (splitAuthorityOnline) {
            if (splitAuthorityIsHost) {
                startOnlineHostServe(random.nextBoolean());
            } else {
                waitingForHostServe = true;
                prepareServe();
                state = GameConfig.GameState.SERVING;
            }
        } else {
            serveToBottom = random.nextBoolean();
            prepareServe();
            state = GameConfig.GameState.SERVING;
        }
    }

    public void showMenuAttractMode() {
        bottomScore = 0;
        topScore = 0;
        currentRally = 0;
        bottomPointerId = MotionEvent.INVALID_POINTER_ID;
        topPointerId = MotionEvent.INVALID_POINTER_ID;
        pendingClientSnapshot = null;
        ballVisualErrX = 0f;
        ballVisualErrY = 0f;
        clearParticles();
        resetPaddlePositions();
        state = GameConfig.GameState.MENU;
        if (viewW > 0f && viewH > 0f) {
            launchBall(random.nextBoolean());
        }
    }

    public void pauseGame() {
        if (state == GameConfig.GameState.PLAYING || state == GameConfig.GameState.SERVING) {
            state = GameConfig.GameState.PAUSED;
        }
    }

    public void resumeGame() {
        if (state == GameConfig.GameState.PAUSED) {
            lastFrameNanos = 0L;
            state = serveTimer > 0f ? GameConfig.GameState.SERVING : GameConfig.GameState.PLAYING;
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        viewW = w;
        viewH = h;
        courtMargin = 14f * density;
        courtLeft = courtMargin;
        courtTop = courtMargin;
        courtRight = viewW - courtMargin;
        courtBottom = viewH - courtMargin;

        paddleW = Math.min(viewW * 0.27f, 130f * density);
        paddleH = 14f * density;
        ballRadius = Math.max(8f * density, Math.min(viewW * 0.025f, 11f * density));

        bottomPaddleY = courtBottom - 54f * density;
        topPaddleY = courtTop + 54f * density;

        baseBallSpeed = viewH * 0.64f;
        maxBallSpeed = viewH * 1.42f;

        bgPaint.setShader(new LinearGradient(
                0f, 0f, 0f, viewH,
                COLOR_BG_TOP, COLOR_BG_BOTTOM,
                Shader.TileMode.CLAMP
        ));
        scorePaint.setTextSize(Math.min(viewW * 0.24f, 110f * density));

        resetPaddlePositions();
        if (state == GameConfig.GameState.MENU) {
            launchBall(random.nextBoolean());
        } else if (state == GameConfig.GameState.SERVING) {
            prepareServe();
        }
    }

    private void resetPaddlePositions() {
        float cx = viewW * 0.5f;
        bottomPaddleX = cx;
        bottomTargetX = cx;
        bottomPaddleVx = 0f;
        topPaddleX = cx;
        topTargetX = cx;
        topPaddleVx = 0f;
    }

    private void prepareServe() {
        ballX = viewW * 0.5f;
        ballY = viewH * 0.5f;
        ballVx = 0f;
        ballVy = 0f;
        ballSpin = 0f;
        ballSpeed = baseBallSpeed;
        currentRally = 0;
        trailCount = 0;
        serveTimer = 0.72f;
        pickNewAiOffset();
    }

    private void launchBall(boolean towardsBottom) {
        launchBallWithAngle(pickRandomServeAngle(), towardsBottom);
    }

    private void launchBallWithAngle(float angleDeg, boolean towardsBottom) {
        ballX = viewW * 0.5f;
        ballY = viewH * 0.5f;
        ballSpin = 0f;
        ballSpeed = baseBallSpeed;
        trailCount = 0;
        double rad = Math.toRadians(angleDeg);
        ballVx = (float) (Math.sin(rad) * ballSpeed);
        ballVy = (float) (Math.cos(rad) * ballSpeed) * (towardsBottom ? 1f : -1f);
        pickNewAiOffset();
    }

    private void stepOnlineSplitBall(float dt) {
        if (Math.abs(ballSpin) > 1f) {
            ballVx += ballSpin * dt;
            ballSpin *= (1f - Math.min(0.95f, dt * 1.4f));
        }

        ballX += ballVx * dt;
        ballY += ballVy * dt;

        // Deterministic left/right wall bounces
        if (ballX - ballRadius < courtLeft) {
            ballX = courtLeft + ballRadius;
            ballVx = Math.abs(ballVx);
            ballSpin *= -0.5f;
            leftWallFlash = 1f;
            spawnSparks(courtLeft + 2f * density, ballY, COLOR_BALL, 7, 1f);
            if (soundEngine != null) soundEngine.playWallBounce();
        } else if (ballX + ballRadius > courtRight) {
            ballX = courtRight - ballRadius;
            ballVx = -Math.abs(ballVx);
            ballSpin *= -0.5f;
            rightWallFlash = 1f;
            spawnSparks(courtRight - 2f * density, ballY, COLOR_BALL, 7, -1f);
            if (soundEngine != null) soundEngine.playWallBounce();
        }

        // My own bottom paddle: 100% locally authoritative!
        float bottomTop = bottomPaddleY - paddleH * 0.5f;
        float bottomBottom = bottomPaddleY + paddleH * 0.5f;
        if (ballVy > 0f
                && ballY + ballRadius >= bottomTop
                && ballY - ballRadius <= bottomBottom
                && ballX + ballRadius >= bottomPaddleX - paddleW * 0.5f
                && ballX - ballRadius <= bottomPaddleX + paddleW * 0.5f) {
            ballY = bottomTop - ballRadius - 0.5f;
            bottomHitPulse = 1f;

            float hitOffset = (ballX - bottomPaddleX) / (paddleW * 0.5f);
            hitOffset = Math.max(-1f, Math.min(1f, hitOffset));
            ballSpeed = Math.min(maxBallSpeed, Math.max(baseBallSpeed, ballSpeed) * 1.055f + 8f * density);
            double bounceAngle = hitOffset * Math.toRadians(58.0);
            ballVx = (float) (Math.sin(bounceAngle) * ballSpeed);
            ballVy = -(float) (Math.cos(bounceAngle) * ballSpeed);
            float maxSpin = viewW * 0.9f;
            ballSpin = Math.max(-maxSpin, Math.min(maxSpin, bottomPaddleVx * 0.28f));

            currentRally++;
            totalHits++;
            if (currentRally > longestRally) longestRally = currentRally;

            spawnSparks(ballX, ballY, COLOR_P1, 14, 0f);
            float speedRatio = (ballSpeed - baseBallSpeed) / Math.max(1f, maxBallSpeed - baseBallSpeed);
            if (speedRatio > 0.35f) {
                shakeIntensity = Math.max(shakeIntensity, (2f + speedRatio * 4f) * density);
            }
            if (soundEngine != null) soundEngine.playPaddleHit(true, speedRatio);
            if (listener != null) listener.onHapticFeedback(false);

            if (lanSyncCallback != null) {
                float courtW = Math.max(1f, courtRight - courtLeft);
                float courtH = Math.max(1f, courtBottom - courtTop);
                lanSyncCallback.onOnlineLocalPaddleHit(
                        (ballX - courtLeft) / courtW,
                        ballVx / courtW,
                        ballVy / courtH,
                        ballSpin / Math.max(1f, viewW),
                        currentRally
                );
            }
            return;
        }

        // Far (opponent) top paddle: predict bounce immediately if opponent's paddle is there,
        // otherwise wait briefly at the far goal line for their HIT or MISS (never freeze!)
        float topBottom = topPaddleY + paddleH * 0.5f;
        if (ballVy < 0f && ballY - ballRadius <= topBottom) {
            if (Math.abs(ballX - topPaddleX) <= paddleW * 0.62f) {
                // Visual prediction while waiting for opponent's exact HIT packet
                ballY = topBottom + ballRadius + 0.5f;
                float hitOffset = Math.max(-1f, Math.min(1f, (ballX - topPaddleX) / (paddleW * 0.5f)));
                ballSpeed = Math.min(maxBallSpeed, Math.max(baseBallSpeed, ballSpeed) * 1.055f + 8f * density);
                double bounceAngle = hitOffset * Math.toRadians(58.0);
                ballVx = (float) (Math.sin(bounceAngle) * ballSpeed);
                ballVy = (float) (Math.cos(bounceAngle) * ballSpeed);
                topHitPulse = 1f;
                return;
            } else if (ballY - ballRadius <= courtTop) {
                ballY = courtTop + ballRadius;
                waitingForOpponentReturn = true;
                waitingOpponentTimer = 0f;
                return;
            }
        }

        // My own bottom goal line: I missed -> opponent scores
        if (ballY - ballRadius > courtBottom) {
            topScore++;
            goalFlashColor = COLOR_P2;
            goalFlashAlpha = 0.32f;
            shakeIntensity = 7f * density;
            spawnSparks(ballX, courtBottom - 8f * density, COLOR_P2, 24, 0f);
            if (listener != null) listener.onHapticFeedback(true);
            if (lanSyncCallback != null) {
                lanSyncCallback.onOnlineLocalMissed();
            }
            finishOnlinePoint(false);
        }
    }

    private void pickNewAiOffset() {
        float spread;
        if (state == GameConfig.GameState.MENU) {
            spread = paddleW * 0.28f;
        } else if (difficulty == GameConfig.Difficulty.EASY) {
            spread = paddleW * 0.55f;
        } else if (difficulty == GameConfig.Difficulty.MEDIUM) {
            spread = paddleW * 0.34f;
        } else {
            spread = paddleW * 0.20f;
        }
        aiAimOffset = (random.nextFloat() * 2f - 1f) * spread;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!running) return;
        if (lastFrameNanos == 0L) {
            lastFrameNanos = frameTimeNanos;
        }
        float dt = (frameTimeNanos - lastFrameNanos) / 1_000_000_000f;
        lastFrameNanos = frameTimeNanos;
        if (dt > 0.04f) dt = 0.04f;
        if (dt < 0f) dt = 0f;

        if (viewW > 0f && viewH > 0f) {
            update(dt);
        }
        invalidate();
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void update(float dt) {
        // Decay visual effects & cooldowns
        if (shakeIntensity > 0f) shakeIntensity = Math.max(0f, shakeIntensity - dt * 28f * density);
        if (leftWallFlash > 0f) leftWallFlash = Math.max(0f, leftWallFlash - dt * 3.5f);
        if (rightWallFlash > 0f) rightWallFlash = Math.max(0f, rightWallFlash - dt * 3.5f);
        if (goalFlashAlpha > 0f) goalFlashAlpha = Math.max(0f, goalFlashAlpha - dt * 2.2f);
        if (bottomHitPulse > 0f) bottomHitPulse = Math.max(0f, bottomHitPulse - dt * 5.0f);
        if (topHitPulse > 0f) topHitPulse = Math.max(0f, topHitPulse - dt * 5.0f);
        if (clientHitFxCooldown > 0f) clientHitFxCooldown = Math.max(0f, clientHitFxCooldown - dt);
        if (clientWallFxCooldown > 0f) clientWallFxCooldown = Math.max(0f, clientWallFxCooldown - dt);

        if (ballVisualErrX != 0f || ballVisualErrY != 0f) {
            float decay = (float) Math.exp(-14.0 * dt);
            ballVisualErrX *= decay;
            ballVisualErrY *= decay;
            if (Math.abs(ballVisualErrX) < 0.3f) ballVisualErrX = 0f;
            if (Math.abs(ballVisualErrY) < 0.3f) ballVisualErrY = 0f;
        }

        updateParticles(dt);

        if (state == GameConfig.GameState.PAUSED || state == GameConfig.GameState.GAME_OVER) {
            if (gameMode == GameConfig.GameMode.LAN_HOST && state == GameConfig.GameState.PAUSED) {
                emitHostSnapshot();
            }
            return;
        }

        float courtW = Math.max(1f, courtRight - courtLeft);

        // Online Public Relay Split-Authority Mode:
        // Each player is 100% authoritative for their own bottom paddle & goal line!
        // Zero ball teleporting behind your paddle, only 1 tiny packet per hit/serve/miss.
        if (splitAuthorityOnline && state != GameConfig.GameState.MENU) {
            updatePlayerPaddle(true, dt);
            float myNormX = (bottomPaddleX - courtLeft) / courtW;
            if (lanSyncCallback != null && Math.abs(myNormX - lastSentLocalNormX) > 0.002f) {
                lastSentLocalNormX = myNormX;
                lanSyncCallback.onLocalPaddleMoved(myNormX);
            }

            topTargetX = courtLeft + remoteTopNormX * courtW;
            updatePlayerPaddle(false, dt);

            if (state == GameConfig.GameState.SERVING) {
                if (waitingForHostServe) {
                    waitingServeTimer += dt;
                    if (waitingServeTimer < 1.2f) {
                        return;
                    }
                    // Safety fallback: never freeze on serve if Host's first SERVE was delayed
                    waitingForHostServe = false;
                    waitingServeTimer = 0f;
                }
                serveTimer -= dt;
                if (serveTimer <= 0f) {
                    serveTimer = 0f;
                    launchBallWithAngle(pendingServeAngleDeg, serveToBottom);
                    state = GameConfig.GameState.PLAYING;
                }
                return;
            }

            if (waitingForOpponentReturn) {
                waitingOpponentTimer += dt;
                // Safety fallback: never freeze forever if a packet is delayed
                if (waitingOpponentTimer > 1.4f) {
                    waitingForOpponentReturn = false;
                    waitingOpponentTimer = 0f;
                    ballVy = Math.abs(ballVy);
                }
                return;
            }

            int subSteps = 4;
            float subDt = dt / subSteps;
            for (int s = 0; s < subSteps; s++) {
                stepOnlineSplitBall(subDt);
                if (state != GameConfig.GameState.PLAYING || waitingForOpponentReturn) {
                    break;
                }
            }
            pushTrail(ballX + ballVisualErrX, ballY + ballVisualErrY);
            return;
        }

        // LAN / Online Client mode:
        // - Local bottom paddle moves immediately and streams at ~33Hz
        // - Top paddle follows Host's ~33Hz paddle stream smoothly
        // - Ball runs full local physics (spin + walls + paddle bounces) and smoothly blends Host events/drift checks!
        if (gameMode == GameConfig.GameMode.LAN_CLIENT && state != GameConfig.GameState.MENU) {
            updatePlayerPaddle(true, dt);
            float myNormX = (bottomPaddleX - courtLeft) / courtW;
            if (lanSyncCallback != null && Math.abs(myNormX - lastSentLocalNormX) > 0.0025f) {
                lastSentLocalNormX = myNormX;
                lanSyncCallback.onLocalPaddleMoved(myNormX);
            }

            topTargetX = courtLeft + remoteTopNormX * courtW;
            updatePlayerPaddle(false, dt);

            LanMultiplayerManager.StateSnapshot snap = pendingClientSnapshot;
            if (snap != null) {
                pendingClientSnapshot = null;
                applyClientSnapshot(snap);
            }

            if (clientHasSyncedOnce && state == GameConfig.GameState.PLAYING) {
                int subSteps = 4;
                float subDt = dt / subSteps;
                for (int s = 0; s < subSteps; s++) {
                    stepClientPredictedBall(subDt);
                }
                pushTrail(ballX + ballVisualErrX, ballY + ballVisualErrY);
            }
            return;
        }

        // Update paddles (Menu / 1P / 2P / LAN_HOST)
        if (state == GameConfig.GameState.MENU) {
            updateAiPaddle(true, dt);
            updateAiPaddle(false, dt);
        } else {
            updatePlayerPaddle(true, dt);
            if (gameMode == GameConfig.GameMode.TWO_PLAYER) {
                updatePlayerPaddle(false, dt);
            } else if (gameMode == GameConfig.GameMode.LAN_HOST) {
                // Stream Host's own paddle at ~33Hz so Client sees buttery-smooth opponent paddle movement
                float myNormX = (bottomPaddleX - courtLeft) / courtW;
                if (lanSyncCallback != null && Math.abs(myNormX - lastSentLocalNormX) > 0.0025f) {
                    lastSentLocalNormX = myNormX;
                    lanSyncCallback.onLocalPaddleMoved(myNormX);
                }
                topTargetX = courtLeft + remoteTopNormX * courtW;
                updatePlayerPaddle(false, dt);
            } else {
                updateAiPaddle(false, dt);
            }
        }

        hostFrameEventFlags = 0;

        if (state == GameConfig.GameState.SERVING) {
            serveTimer -= dt;
            if (serveTimer <= 0f) {
                serveTimer = 0f;
                launchBall(serveToBottom);
                state = GameConfig.GameState.PLAYING;
                hostFrameEventFlags |= LanMultiplayerManager.EVENT_SERVE_LAUNCH;
            }
            if (gameMode == GameConfig.GameMode.LAN_HOST) {
                emitHostSnapshot();
            }
            return;
        }

        pushTrail(ballX, ballY);

        int subSteps = 4;
        float subDt = dt / subSteps;
        for (int s = 0; s < subSteps; s++) {
            stepBall(subDt);
            if (state != GameConfig.GameState.PLAYING && state != GameConfig.GameState.MENU) {
                break;
            }
        }

        if (gameMode == GameConfig.GameMode.LAN_HOST) {
            emitHostSnapshot();
        }
    }

    private void emitHostSnapshot() {
        if (lanSyncCallback == null) return;
        float courtW = Math.max(1f, courtRight - courtLeft);
        float courtH = Math.max(1f, courtBottom - courtTop);
        hostOutSnapshot.ballX = (ballX - courtLeft) / courtW;
        hostOutSnapshot.ballY = (ballY - courtTop) / courtH;
        hostOutSnapshot.ballVx = ballVx / courtW;
        hostOutSnapshot.ballVy = ballVy / courtH;
        hostOutSnapshot.ballSpin = ballSpin / Math.max(1f, viewW);
        hostOutSnapshot.hostPaddleX = (bottomPaddleX - courtLeft) / courtW;
        hostOutSnapshot.clientPaddleX = (topPaddleX - courtLeft) / courtW;
        hostOutSnapshot.hostScore = bottomScore;
        hostOutSnapshot.clientScore = topScore;
        hostOutSnapshot.rally = currentRally;
        hostOutSnapshot.longestRally = longestRally;
        hostOutSnapshot.totalHits = totalHits;
        if (state == GameConfig.GameState.SERVING) {
            hostOutSnapshot.stateCode = 0;
        } else if (state == GameConfig.GameState.PLAYING) {
            hostOutSnapshot.stateCode = 1;
        } else if (state == GameConfig.GameState.PAUSED) {
            hostOutSnapshot.stateCode = 2;
        } else {
            hostOutSnapshot.stateCode = 3;
        }
        hostOutSnapshot.serveTimer = serveTimer;
        hostOutSnapshot.serveToHost = serveToBottom;
        hostOutSnapshot.eventFlags = hostFrameEventFlags;
        lanSyncCallback.onHostStateReady(hostOutSnapshot);
    }

    private void applyClientSnapshot(LanMultiplayerManager.StateSnapshot s) {
        float courtW = Math.max(1f, courtRight - courtLeft);
        float courtH = Math.max(1f, courtBottom - courtTop);

        float authX = courtLeft + s.ballX * courtW;
        float authY = courtTop + (1f - s.ballY) * courtH;
        float authVx = s.ballVx * courtW;
        float authVy = -s.ballVy * courtH;
        float authSpin = s.ballSpin * viewW;

        boolean resetPos = !clientHasSyncedOnce
                || s.stateCode == 0
                || (s.eventFlags & LanMultiplayerManager.EVENT_SERVE_LAUNCH) != 0
                || (s.eventFlags & (LanMultiplayerManager.EVENT_HOST_SCORED | LanMultiplayerManager.EVENT_CLIENT_SCORED)) != 0;

        if (resetPos) {
            ballX = authX;
            ballY = authY;
            ballVisualErrX = 0f;
            ballVisualErrY = 0f;
        } else {
            // Absorb any discrepancy into a smoothly decaying visual offset — zero teleporting!
            float prevVisX = ballX + ballVisualErrX;
            float prevVisY = ballY + ballVisualErrY;
            ballX = authX;
            ballY = authY;
            float errX = prevVisX - ballX;
            float errY = prevVisY - ballY;
            float maxBlend = viewW * 0.16f;
            float dist = (float) Math.hypot(errX, errY);
            if (dist > maxBlend) {
                // Only snap if hugely desynced (e.g. long packet dropout)
                ballVisualErrX = 0f;
                ballVisualErrY = 0f;
            } else {
                ballVisualErrX = errX;
                ballVisualErrY = errY;
            }
        }

        ballVx = authVx;
        ballVy = authVy;
        ballSpin = authSpin;
        ballSpeed = Math.max(baseBallSpeed, (float) Math.hypot(ballVx, ballVy));

        // Keep top paddle synced if snapshot arrives before dedicated paddle packet
        remoteTopNormX = Math.max(0f, Math.min(1f, s.hostPaddleX));
        if (!clientHasSyncedOnce) {
            topPaddleX = courtLeft + remoteTopNormX * courtW;
            topTargetX = topPaddleX;
            clientHasSyncedOnce = true;
        }

        bottomScore = s.clientScore;
        topScore = s.hostScore;
        currentRally = s.rally;
        longestRally = s.longestRally;
        totalHits = s.totalHits;
        serveTimer = s.serveTimer;
        serveToBottom = !s.serveToHost;

        if (s.stateCode == 0) {
            state = GameConfig.GameState.SERVING;
            trailCount = 0;
        } else if (s.stateCode == 1) {
            state = GameConfig.GameState.PLAYING;
        } else if (s.stateCode == 2) {
            state = GameConfig.GameState.PAUSED;
        } else if (s.stateCode == 3) {
            state = GameConfig.GameState.GAME_OVER;
        }

        // Play discrete FX only if local client physics didn't already trigger them milliseconds ago
        int flags = s.eventFlags;
        if ((flags & LanMultiplayerManager.EVENT_PADDLE_HIT) != 0 && clientHitFxCooldown <= 0f) {
            boolean nearBottom = ballY > viewH * 0.5f;
            if (nearBottom) {
                bottomHitPulse = 1f;
                spawnSparks(ballX, ballY, COLOR_P1, 14, 0f);
            } else {
                topHitPulse = 1f;
                spawnSparks(ballX, ballY, COLOR_P2, 14, 0f);
            }
            if (soundEngine != null) {
                soundEngine.playPaddleHit(nearBottom, Math.min(1f, currentRally * 0.08f));
            }
            if (listener != null) {
                listener.onHapticFeedback(false);
            }
            clientHitFxCooldown = 0.14f;
        }
        if ((flags & LanMultiplayerManager.EVENT_WALL_BOUNCE) != 0 && clientWallFxCooldown <= 0f) {
            if (ballX < viewW * 0.5f) {
                leftWallFlash = 1f;
                spawnSparks(courtLeft + 2f * density, ballY, COLOR_BALL, 7, 1f);
            } else {
                rightWallFlash = 1f;
                spawnSparks(courtRight - 2f * density, ballY, COLOR_BALL, 7, -1f);
            }
            if (soundEngine != null) {
                soundEngine.playWallBounce();
            }
            clientWallFxCooldown = 0.14f;
        }
        if ((flags & LanMultiplayerManager.EVENT_CLIENT_SCORED) != 0) {
            goalFlashColor = COLOR_P1;
            goalFlashAlpha = 0.32f;
            shakeIntensity = 7f * density;
            spawnSparks(ballX, courtTop + 8f * density, COLOR_P1, 24, 0f);
            if (soundEngine != null && state != GameConfig.GameState.GAME_OVER) {
                soundEngine.playScore(true);
            }
            if (listener != null) {
                listener.onHapticFeedback(true);
            }
        } else if ((flags & LanMultiplayerManager.EVENT_HOST_SCORED) != 0) {
            goalFlashColor = COLOR_P2;
            goalFlashAlpha = 0.32f;
            shakeIntensity = 7f * density;
            spawnSparks(ballX, courtBottom - 8f * density, COLOR_P2, 24, 0f);
            if (soundEngine != null && state != GameConfig.GameState.GAME_OVER) {
                soundEngine.playScore(false);
            }
            if (listener != null) {
                listener.onHapticFeedback(true);
            }
        }

        if (state == GameConfig.GameState.GAME_OVER && !clientGameOverNotified) {
            clientGameOverNotified = true;
            boolean clientWon = bottomScore > topScore;
            if (soundEngine != null) {
                if (clientWon) {
                    soundEngine.playWin();
                } else {
                    soundEngine.playScore(false);
                }
            }
            if (listener != null) {
                listener.onGameOver(clientWon, bottomScore, topScore, longestRally, totalHits);
            }
        }
    }

    /**
     * Full local deterministic physics on Client between Host events/drift checks:
     * mirrors Host spin, wall bounces, and paddle bounces so motion is 60/120fps smooth
     * with instant local paddle response. Host remains authoritative for goals & scores.
     */
    private void stepClientPredictedBall(float dt) {
        if (Math.abs(ballSpin) > 1f) {
            ballVx += ballSpin * dt;
            ballSpin *= (1f - Math.min(0.95f, dt * 1.4f));
        }

        ballX += ballVx * dt;
        ballY += ballVy * dt;

        // Left / Right walls
        if (ballX - ballRadius < courtLeft) {
            ballX = courtLeft + ballRadius;
            ballVx = Math.abs(ballVx);
            ballSpin *= -0.5f;
            if (clientWallFxCooldown <= 0f) {
                leftWallFlash = 1f;
                spawnSparks(courtLeft + 2f * density, ballY, COLOR_BALL, 7, 1f);
                if (soundEngine != null) soundEngine.playWallBounce();
                clientWallFxCooldown = 0.20f;
            }
        } else if (ballX + ballRadius > courtRight) {
            ballX = courtRight - ballRadius;
            ballVx = -Math.abs(ballVx);
            ballSpin *= -0.5f;
            if (clientWallFxCooldown <= 0f) {
                rightWallFlash = 1f;
                spawnSparks(courtRight - 2f * density, ballY, COLOR_BALL, 7, -1f);
                if (soundEngine != null) soundEngine.playWallBounce();
                clientWallFxCooldown = 0.20f;
            }
        }

        // Local bottom paddle bounce prediction (instant hit feel!)
        float bottomTop = bottomPaddleY - paddleH * 0.5f;
        float bottomBottom = bottomPaddleY + paddleH * 0.5f;
        if (ballVy > 0f
                && ballY + ballRadius >= bottomTop
                && ballY - ballRadius <= bottomBottom
                && ballX + ballRadius >= bottomPaddleX - paddleW * 0.5f
                && ballX - ballRadius <= bottomPaddleX + paddleW * 0.5f) {
            applyPredictedPaddleBounce(true);
            return;
        }

        // Opponent top paddle bounce prediction
        float topTop = topPaddleY - paddleH * 0.5f;
        float topBottom = topPaddleY + paddleH * 0.5f;
        if (ballVy < 0f
                && ballY - ballRadius <= topBottom
                && ballY + ballRadius >= topTop
                && ballX + ballRadius >= topPaddleX - paddleW * 0.5f
                && ballX - ballRadius <= topPaddleX + paddleW * 0.5f) {
            applyPredictedPaddleBounce(false);
            return;
        }

        // Clamp near goal lines while waiting for Host's authoritative goal packet
        if (ballY < courtTop - ballRadius) ballY = courtTop - ballRadius;
        if (ballY > courtBottom + ballRadius) ballY = courtBottom + ballRadius;
    }

    private void applyPredictedPaddleBounce(boolean isBottom) {
        float paddleX = isBottom ? bottomPaddleX : topPaddleX;
        float paddleVx = isBottom ? bottomPaddleVx : topPaddleVx;

        if (isBottom) {
            ballY = bottomPaddleY - paddleH * 0.5f - ballRadius - 0.5f;
            bottomHitPulse = 1f;
        } else {
            ballY = topPaddleY + paddleH * 0.5f + ballRadius + 0.5f;
            topHitPulse = 1f;
        }

        float hitOffset = (ballX - paddleX) / (paddleW * 0.5f);
        hitOffset = Math.max(-1f, Math.min(1f, hitOffset));

        ballSpeed = Math.min(maxBallSpeed, Math.max(baseBallSpeed, (float) Math.hypot(ballVx, ballVy)) * 1.055f + 8f * density);
        double maxAngleRad = Math.toRadians(58.0);
        double bounceAngle = hitOffset * maxAngleRad;

        ballVx = (float) (Math.sin(bounceAngle) * ballSpeed);
        ballVy = (float) (Math.cos(bounceAngle) * ballSpeed) * (isBottom ? -1f : 1f);

        float maxSpin = viewW * 0.9f;
        ballSpin = Math.max(-maxSpin, Math.min(maxSpin, paddleVx * 0.28f));

        if (clientHitFxCooldown <= 0f) {
            int sparkColor = isBottom ? COLOR_P1 : COLOR_P2;
            spawnSparks(ballX, ballY, sparkColor, 14, 0f);
            if (soundEngine != null) {
                soundEngine.playPaddleHit(isBottom, Math.min(1f, currentRally * 0.08f));
            }
            if (listener != null) {
                listener.onHapticFeedback(false);
            }
            clientHitFxCooldown = 0.22f;
        }
    }

    private void updatePlayerPaddle(boolean isBottom, float dt) {
        float minX = courtLeft + paddleW * 0.5f + 4f * density;
        float maxX = courtRight - paddleW * 0.5f - 4f * density;
        if (isBottom) {
            float clamped = Math.max(minX, Math.min(maxX, bottomTargetX));
            float prevX = bottomPaddleX;
            float follow = Math.min(1f, dt * 32f);
            bottomPaddleX += (clamped - bottomPaddleX) * follow;
            bottomPaddleVx = dt > 0.0001f ? (bottomPaddleX - prevX) / dt : 0f;
        } else {
            float clamped = Math.max(minX, Math.min(maxX, topTargetX));
            float prevX = topPaddleX;
            float follow = Math.min(1f, dt * 26f);
            topPaddleX += (clamped - topPaddleX) * follow;
            topPaddleVx = dt > 0.0001f ? (topPaddleX - prevX) / dt : 0f;
        }
    }

    private void updateAiPaddle(boolean isBottom, float dt) {
        aiErrorTimer += dt;
        if (aiErrorTimer > 1.2f) {
            aiErrorTimer = 0f;
            pickNewAiOffset();
        }

        float maxSpeed;
        float reactionZone;
        boolean predictBounce;

        if (state == GameConfig.GameState.MENU) {
            maxSpeed = viewW * 1.15f;
            reactionZone = 0.1f;
            predictBounce = true;
        } else if (difficulty == GameConfig.Difficulty.EASY) {
            maxSpeed = viewW * 0.68f;
            reactionZone = 0.52f;
            predictBounce = false;
        } else if (difficulty == GameConfig.Difficulty.MEDIUM) {
            maxSpeed = viewW * 1.02f;
            reactionZone = 0.30f;
            predictBounce = false;
        } else {
            maxSpeed = viewW * 1.48f;
            reactionZone = 0.0f;
            predictBounce = true;
        }

        boolean ballApproaching = isBottom ? (ballVy > 0f) : (ballVy < 0f);
        float desiredX = viewW * 0.5f;

        if (ballApproaching) {
            boolean inZone = isBottom
                    ? (ballY >= viewH * reactionZone)
                    : (ballY <= viewH * (1f - reactionZone));
            if (inZone) {
                float targetY = isBottom ? (bottomPaddleY - paddleH * 0.5f) : (topPaddleY + paddleH * 0.5f);
                if (predictBounce && Math.abs(ballVy) > 10f) {
                    desiredX = predictBallXAtY(targetY) + aiAimOffset;
                } else {
                    desiredX = ballX + aiAimOffset;
                }
            }
        }

        float minX = courtLeft + paddleW * 0.5f + 4f * density;
        float maxX = courtRight - paddleW * 0.5f - 4f * density;
        desiredX = Math.max(minX, Math.min(maxX, desiredX));

        float currentX = isBottom ? bottomPaddleX : topPaddleX;
        float diff = desiredX - currentX;
        float maxStep = maxSpeed * dt;
        float step = Math.max(-maxStep, Math.min(maxStep, diff));

        if (isBottom) {
            bottomPaddleX += step;
            bottomPaddleVx = dt > 0.0001f ? step / dt : 0f;
        } else {
            topPaddleX += step;
            topPaddleVx = dt > 0.0001f ? step / dt : 0f;
        }
    }

    private float predictBallXAtY(float targetY) {
        float timeToReach = (targetY - ballY) / ballVy;
        if (timeToReach <= 0f || timeToReach > 3f) {
            return ballX;
        }
        float projectedX = ballX + ballVx * timeToReach;
        float minX = courtLeft + ballRadius;
        float maxX = courtRight - ballRadius;
        float span = maxX - minX;
        if (span <= 1f) return viewW * 0.5f;

        float rel = projectedX - minX;
        float period = 2f * span;
        rel = rel % period;
        if (rel < 0f) rel += period;
        if (rel > span) rel = period - rel;
        return minX + rel;
    }

    private void stepBall(float dt) {
        if (Math.abs(ballSpin) > 1f) {
            ballVx += ballSpin * dt;
            ballSpin *= (1f - Math.min(0.95f, dt * 1.4f));
        }

        ballX += ballVx * dt;
        ballY += ballVy * dt;

        // Left / Right wall bounces
        if (ballX - ballRadius < courtLeft) {
            ballX = courtLeft + ballRadius;
            ballVx = Math.abs(ballVx);
            ballSpin *= -0.5f;
            leftWallFlash = 1f;
            hostFrameEventFlags |= LanMultiplayerManager.EVENT_WALL_BOUNCE;
            spawnSparks(courtLeft + 2f * density, ballY, COLOR_BALL, 7, 1f);
            if (state == GameConfig.GameState.PLAYING && soundEngine != null) {
                soundEngine.playWallBounce();
            }
        } else if (ballX + ballRadius > courtRight) {
            ballX = courtRight - ballRadius;
            ballVx = -Math.abs(ballVx);
            ballSpin *= -0.5f;
            rightWallFlash = 1f;
            hostFrameEventFlags |= LanMultiplayerManager.EVENT_WALL_BOUNCE;
            spawnSparks(courtRight - 2f * density, ballY, COLOR_BALL, 7, -1f);
            if (state == GameConfig.GameState.PLAYING && soundEngine != null) {
                soundEngine.playWallBounce();
            }
        }

        // Bottom paddle collision
        float bottomTop = bottomPaddleY - paddleH * 0.5f;
        float bottomBottom = bottomPaddleY + paddleH * 0.5f;
        if (ballVy > 0f
                && ballY + ballRadius >= bottomTop
                && ballY - ballRadius <= bottomBottom
                && ballX + ballRadius >= bottomPaddleX - paddleW * 0.5f
                && ballX - ballRadius <= bottomPaddleX + paddleW * 0.5f) {
            handlePaddleBounce(true);
            return;
        }

        // Top paddle collision
        float topTop = topPaddleY - paddleH * 0.5f;
        float topBottom = topPaddleY + paddleH * 0.5f;
        if (ballVy < 0f
                && ballY - ballRadius <= topBottom
                && ballY + ballRadius >= topTop
                && ballX + ballRadius >= topPaddleX - paddleW * 0.5f
                && ballX - ballRadius <= topPaddleX + paddleW * 0.5f) {
            handlePaddleBounce(false);
            return;
        }

        // Goal checks
        if (ballY - ballRadius > courtBottom) {
            onGoalScored(false);
        } else if (ballY + ballRadius < courtTop) {
            onGoalScored(true);
        }
    }

    private void handlePaddleBounce(boolean isBottom) {
        float paddleX = isBottom ? bottomPaddleX : topPaddleX;
        float paddleVx = isBottom ? bottomPaddleVx : topPaddleVx;

        if (isBottom) {
            ballY = bottomPaddleY - paddleH * 0.5f - ballRadius - 0.5f;
            bottomHitPulse = 1f;
        } else {
            ballY = topPaddleY + paddleH * 0.5f + ballRadius + 0.5f;
            topHitPulse = 1f;
        }

        float hitOffset = (ballX - paddleX) / (paddleW * 0.5f);
        hitOffset = Math.max(-1f, Math.min(1f, hitOffset));

        ballSpeed = Math.min(maxBallSpeed, ballSpeed * 1.055f + 8f * density);

        double maxAngleRad = Math.toRadians(58.0);
        double bounceAngle = hitOffset * maxAngleRad;

        ballVx = (float) (Math.sin(bounceAngle) * ballSpeed);
        ballVy = (float) (Math.cos(bounceAngle) * ballSpeed) * (isBottom ? -1f : 1f);

        float maxSpin = viewW * 0.9f;
        ballSpin = Math.max(-maxSpin, Math.min(maxSpin, paddleVx * 0.28f));

        hostFrameEventFlags |= LanMultiplayerManager.EVENT_PADDLE_HIT;
        int sparkColor = isBottom ? COLOR_P1 : COLOR_P2;
        spawnSparks(ballX, ballY, sparkColor, 14, 0f);

        float speedRatio = (ballSpeed - baseBallSpeed) / Math.max(1f, maxBallSpeed - baseBallSpeed);
        if (speedRatio > 0.35f) {
            shakeIntensity = Math.max(shakeIntensity, (2f + speedRatio * 4f) * density);
        }

        if (state == GameConfig.GameState.PLAYING) {
            currentRally++;
            totalHits++;
            if (currentRally > longestRally) {
                longestRally = currentRally;
            }
            if (soundEngine != null) {
                soundEngine.playPaddleHit(isBottom, speedRatio);
            }
            if (listener != null) {
                listener.onHapticFeedback(false);
            }
        }
        pickNewAiOffset();
    }

    private void onGoalScored(boolean bottomScored) {
        if (state == GameConfig.GameState.MENU) {
            launchBall(!bottomScored);
            return;
        }

        if (bottomScored) {
            bottomScore++;
            goalFlashColor = COLOR_P1;
            hostFrameEventFlags |= LanMultiplayerManager.EVENT_HOST_SCORED;
            spawnSparks(ballX, courtTop + 8f * density, COLOR_P1, 24, 0f);
        } else {
            topScore++;
            goalFlashColor = COLOR_P2;
            hostFrameEventFlags |= LanMultiplayerManager.EVENT_CLIENT_SCORED;
            spawnSparks(ballX, courtBottom - 8f * density, COLOR_P2, 24, 0f);
        }

        goalFlashAlpha = 0.32f;
        shakeIntensity = 7f * density;

        if (listener != null) {
            listener.onHapticFeedback(true);
        }

        if (bottomScore >= targetScore || topScore >= targetScore) {
            state = GameConfig.GameState.GAME_OVER;
            boolean bottomWon = bottomScore > topScore;
            if (soundEngine != null) {
                if (bottomWon || gameMode == GameConfig.GameMode.TWO_PLAYER) {
                    soundEngine.playWin();
                } else {
                    soundEngine.playScore(false);
                }
            }
            if (listener != null) {
                listener.onGameOver(bottomWon, bottomScore, topScore, longestRally, totalHits);
            }
        } else {
            if (soundEngine != null) {
                soundEngine.playScore(bottomScored || gameMode == GameConfig.GameMode.TWO_PLAYER);
            }
            serveToBottom = !bottomScored;
            prepareServe();
            state = GameConfig.GameState.SERVING;
        }
    }

    private void pushTrail(float x, float y) {
        int limit = Math.min(trailCount, TRAIL_CAPACITY - 1);
        for (int i = limit; i > 0; i--) {
            trailX[i] = trailX[i - 1];
            trailY[i] = trailY[i - 1];
        }
        trailX[0] = x;
        trailY[0] = y;
        if (trailCount < TRAIL_CAPACITY) {
            trailCount++;
        }
    }

    private void clearParticles() {
        for (Particle p : particles) {
            p.active = false;
        }
    }

    private void spawnSparks(float x, float y, int color, int count, float xBias) {
        int spawned = 0;
        for (int i = 0; i < MAX_PARTICLES && spawned < count; i++) {
            Particle p = particles[i];
            if (!p.active) {
                p.active = true;
                p.x = x;
                p.y = y;
                double angle = random.nextDouble() * Math.PI * 2.0;
                float speed = (80f + random.nextFloat() * 240f) * density;
                p.vx = (float) Math.cos(angle) * speed + xBias * 90f * density;
                p.vy = (float) Math.sin(angle) * speed;
                p.maxLife = 0.22f + random.nextFloat() * 0.26f;
                p.life = p.maxLife;
                p.radius = (2f + random.nextFloat() * 2.6f) * density;
                p.color = color;
                spawned++;
            }
        }
    }

    private void updateParticles(float dt) {
        for (Particle p : particles) {
            if (!p.active) continue;
            p.life -= dt;
            if (p.life <= 0f) {
                p.active = false;
                continue;
            }
            p.x += p.vx * dt;
            p.y += p.vy * dt;
            p.vx *= (1f - Math.min(0.9f, dt * 4.5f));
            p.vy *= (1f - Math.min(0.9f, dt * 4.5f));
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (state != GameConfig.GameState.PLAYING && state != GameConfig.GameState.SERVING) {
            return false;
        }

        int action = event.getActionMasked();
        int actionIndex = event.getActionIndex();
        int pointerId = event.getPointerId(actionIndex);
        float halfY = viewH * 0.5f;
        boolean singleLocalPaddle = gameMode != GameConfig.GameMode.TWO_PLAYER;

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                float x = event.getX(actionIndex);
                float y = event.getY(actionIndex);
                if (singleLocalPaddle) {
                    if (bottomPointerId == MotionEvent.INVALID_POINTER_ID) {
                        bottomPointerId = pointerId;
                        bottomTargetX = x;
                    }
                } else {
                    if (y >= halfY && bottomPointerId == MotionEvent.INVALID_POINTER_ID) {
                        bottomPointerId = pointerId;
                        bottomTargetX = x;
                    } else if (y < halfY && topPointerId == MotionEvent.INVALID_POINTER_ID) {
                        topPointerId = pointerId;
                        topTargetX = x;
                    }
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                int count = event.getPointerCount();
                for (int i = 0; i < count; i++) {
                    int id = event.getPointerId(i);
                    if (id == bottomPointerId) {
                        bottomTargetX = event.getX(i);
                    } else if (id == topPointerId && !singleLocalPaddle) {
                        topTargetX = event.getX(i);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                if (pointerId == bottomPointerId) {
                    bottomPointerId = MotionEvent.INVALID_POINTER_ID;
                } else if (pointerId == topPointerId) {
                    topPointerId = MotionEvent.INVALID_POINTER_ID;
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL: {
                bottomPointerId = MotionEvent.INVALID_POINTER_ID;
                topPointerId = MotionEvent.INVALID_POINTER_ID;
                break;
            }
            default:
                break;
        }
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (viewW <= 0f || viewH <= 0f) return;

        canvas.save();
        if (shakeIntensity > 0.2f) {
            float dx = (random.nextFloat() * 2f - 1f) * shakeIntensity;
            float dy = (random.nextFloat() * 2f - 1f) * shakeIntensity;
            canvas.translate(dx, dy);
        }

        canvas.drawRect(0f, 0f, viewW, viewH, bgPaint);

        if (goalFlashAlpha > 0.01f) {
            int alpha = (int) (goalFlashAlpha * 255f);
            int tint = Color.argb(alpha, Color.red(goalFlashColor), Color.green(goalFlashColor), Color.blue(goalFlashColor));
            canvas.drawColor(tint);
        }

        drawCourt(canvas);

        if (state != GameConfig.GameState.MENU) {
            drawScoreboard(canvas);
        }

        drawWallFlashes(canvas);
        drawPaddle(canvas, topPaddleX, topPaddleY, COLOR_P2, COLOR_P2_GLOW, topHitPulse);
        drawPaddle(canvas, bottomPaddleX, bottomPaddleY, COLOR_P1, COLOR_P1_GLOW, bottomHitPulse);
        drawBallAndTrail(canvas);
        drawParticles(canvas);

        canvas.restore();
    }

    private void drawCourt(Canvas canvas) {
        float corner = 22f * density;
        tempRect.set(courtLeft, courtTop, courtRight, courtBottom);
        canvas.drawRoundRect(tempRect, corner, corner, courtBorderPaint);

        float midY = viewH * 0.5f;
        canvas.drawLine(courtLeft + 10f * density, midY, courtRight - 10f * density, midY, centerLinePaint);
        canvas.drawCircle(viewW * 0.5f, midY, 44f * density, courtBorderPaint);
    }

    private void drawScoreboard(Canvas canvas) {
        float cx = viewW * 0.5f;
        float midY = viewH * 0.5f;
        float offset = viewH * 0.16f;

        scorePaint.setColor(Color.argb(46, 251, 113, 133));
        String topStr = String.valueOf(topScore);
        if (gameMode == GameConfig.GameMode.TWO_PLAYER) {
            canvas.save();
            canvas.rotate(180f, cx, midY - offset);
            canvas.drawText(topStr, cx, midY - offset + scorePaint.getTextSize() * 0.35f, scorePaint);
            canvas.restore();
        } else {
            canvas.drawText(topStr, cx, midY - offset + scorePaint.getTextSize() * 0.35f, scorePaint);
        }

        scorePaint.setColor(Color.argb(46, 34, 211, 238));
        canvas.drawText(String.valueOf(bottomScore), cx, midY + offset + scorePaint.getTextSize() * 0.35f, scorePaint);

        if (gameMode == GameConfig.GameMode.LAN_HOST || gameMode == GameConfig.GameMode.LAN_CLIENT) {
            if (!topPlayerLabel.isEmpty()) {
                labelPaint.setColor(Color.argb(120, 251, 113, 133));
                canvas.drawText(topPlayerLabel, cx, courtTop + 26f * density, labelPaint);
            }
            if (!bottomPlayerLabel.isEmpty()) {
                labelPaint.setColor(Color.argb(120, 34, 211, 238));
                canvas.drawText(bottomPlayerLabel, cx, courtBottom - 18f * density, labelPaint);
            }
        }

        if (currentRally >= 3 && state == GameConfig.GameState.PLAYING) {
            labelPaint.setColor(Color.argb(190, 248, 250, 252));
            canvas.drawText("RALLY " + currentRally, cx, midY - 54f * density, labelPaint);
        }
    }

    private void drawWallFlashes(Canvas canvas) {
        float renderY = ballY + ballVisualErrY;
        if (leftWallFlash > 0.01f) {
            int alpha = (int) (leftWallFlash * 200f);
            wallFlashPaint.setColor(Color.argb(alpha, 248, 250, 252));
            canvas.drawLine(courtLeft, renderY - 40f * density, courtLeft, renderY + 40f * density, wallFlashPaint);
        }
        if (rightWallFlash > 0.01f) {
            int alpha = (int) (rightWallFlash * 200f);
            wallFlashPaint.setColor(Color.argb(alpha, 248, 250, 252));
            canvas.drawLine(courtRight, renderY - 40f * density, courtRight, renderY + 40f * density, wallFlashPaint);
        }
    }

    private void drawPaddle(Canvas canvas, float cx, float cy, int color, int glowColor, float pulse) {
        float w = paddleW * (1f + pulse * 0.06f);
        float h = paddleH * (1f - pulse * 0.12f);
        float halfW = w * 0.5f;
        float halfH = h * 0.5f;
        float radius = halfH;

        glowPaint.setColor(glowColor);
        float glowPad = (6f + pulse * 5f) * density;
        tempRect.set(cx - halfW - glowPad, cy - halfH - glowPad * 0.6f, cx + halfW + glowPad, cy + halfH + glowPad * 0.6f);
        canvas.drawRoundRect(tempRect, radius + glowPad, radius + glowPad, glowPaint);

        paddlePaint.setColor(color);
        tempRect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
        canvas.drawRoundRect(tempRect, radius, radius, paddlePaint);

        paddlePaint.setColor(Color.argb(110, 255, 255, 255));
        tempRect.set(cx - halfW * 0.72f, cy - halfH * 0.55f, cx + halfW * 0.72f, cy - halfH * 0.1f);
        canvas.drawRoundRect(tempRect, radius * 0.5f, radius * 0.5f, paddlePaint);
    }

    private void drawBallAndTrail(Canvas canvas) {
        float renderX = ballX + ballVisualErrX;
        float renderY = ballY + ballVisualErrY;

        for (int i = trailCount - 1; i >= 0; i--) {
            float frac = 1f - ((float) i / TRAIL_CAPACITY);
            int alpha = (int) (frac * frac * 115f);
            float r = ballRadius * (0.35f + 0.62f * frac);
            boolean highSpin = Math.abs(ballSpin) > viewW * 0.25f;
            if (highSpin) {
                trailPaint.setColor(Color.argb(alpha, 251, 191, 36));
            } else {
                trailPaint.setColor(Color.argb(alpha, 248, 250, 252));
            }
            canvas.drawCircle(trailX[i], trailY[i], r, trailPaint);
        }

        if (state == GameConfig.GameState.SERVING) {
            float progress = 1f - Math.max(0f, Math.min(1f, serveTimer / 0.72f));
            float ringR = ballRadius * (1.4f + (1f - progress) * 2.4f);
            int ringColor = serveToBottom ? COLOR_P1 : COLOR_P2;
            serveRingPaint.setColor(Color.argb((int) (progress * 210f), Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor)));
            canvas.drawCircle(renderX, renderY, ringR, serveRingPaint);
        }

        // Ball glow (zero per-frame allocations)
        boolean spinActive = Math.abs(ballSpin) > viewW * 0.25f;
        int haloColor = spinActive ? COLOR_BALL_SPIN : COLOR_BALL;
        glowPaint.setColor(Color.argb(38, Color.red(haloColor), Color.green(haloColor), Color.blue(haloColor)));
        canvas.drawCircle(renderX, renderY, ballRadius * 2.2f, glowPaint);
        glowPaint.setColor(Color.argb(72, Color.red(haloColor), Color.green(haloColor), Color.blue(haloColor)));
        canvas.drawCircle(renderX, renderY, ballRadius * 1.45f, glowPaint);

        ballPaint.setColor(COLOR_BALL);
        canvas.drawCircle(renderX, renderY, ballRadius, ballPaint);
    }

    private void drawParticles(Canvas canvas) {
        for (Particle p : particles) {
            if (!p.active) continue;
            float frac = Math.max(0f, p.life / p.maxLife);
            int alpha = (int) (frac * 235f);
            particlePaint.setColor(Color.argb(alpha, Color.red(p.color), Color.green(p.color), Color.blue(p.color)));
            canvas.drawCircle(p.x, p.y, p.radius * (0.4f + 0.6f * frac), particlePaint);
        }
    }
}
