package com.example.pingpong;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.security.SecureRandom;

public final class GameConfig {

    public enum GameMode {
        VS_AI,
        TWO_PLAYER,
        LAN_HOST,
        LAN_CLIENT
    }

    public enum Difficulty {
        EASY,
        MEDIUM,
        HARD
    }

    public enum GameState {
        MENU,
        SERVING,
        PLAYING,
        PAUSED,
        GAME_OVER
    }

    private static final String PREFS_NAME = "ping_pong_prefs";
    private static final String KEY_MODE = "mode";
    private static final String KEY_DIFFICULTY = "difficulty";
    private static final String KEY_TARGET_SCORE = "target_score";
    private static final String KEY_SOUND = "sound_enabled";
    private static final String KEY_BEST_RALLY = "best_rally";
    private static final String KEY_AI_WINS = "ai_wins";
    private static final String KEY_PLAYER_NAME = "player_name";
    private static final String KEY_USER_ID = "user_id";

    private static final String ID_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";

    private final SharedPreferences prefs;

    public GameMode mode;
    public Difficulty difficulty;
    public int targetScore;
    public boolean soundEnabled;
    public int bestRally;
    public int aiWins;
    public String playerName;
    public String userId;

    public GameConfig(Context context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int modeIdx = prefs.getInt(KEY_MODE, 0);
        if (modeIdx == 1) {
            mode = GameMode.TWO_PLAYER;
        } else if (modeIdx == 2) {
            mode = GameMode.LAN_HOST;
        } else {
            mode = GameMode.VS_AI;
        }

        int diffIdx = prefs.getInt(KEY_DIFFICULTY, 1);
        if (diffIdx <= 0) {
            difficulty = Difficulty.EASY;
        } else if (diffIdx >= 2) {
            difficulty = Difficulty.HARD;
        } else {
            difficulty = Difficulty.MEDIUM;
        }

        targetScore = prefs.getInt(KEY_TARGET_SCORE, 7);
        if (targetScore != 5 && targetScore != 7 && targetScore != 11) {
            targetScore = 7;
        }

        soundEnabled = prefs.getBoolean(KEY_SOUND, true);
        bestRally = prefs.getInt(KEY_BEST_RALLY, 0);
        aiWins = prefs.getInt(KEY_AI_WINS, 0);

        String defaultName = Build.MODEL != null && Build.MODEL.trim().length() > 0
                ? Build.MODEL.trim()
                : "Player";
        if (defaultName.length() > 16) {
            defaultName = defaultName.substring(0, 16).trim();
        }
        playerName = prefs.getString(KEY_PLAYER_NAME, defaultName);

        String savedId = prefs.getString(KEY_USER_ID, null);
        if (savedId == null || savedId.trim().isEmpty()) {
            savedId = generateUniqueId();
            prefs.edit().putString(KEY_USER_ID, savedId).apply();
        }
        userId = savedId;
    }

    private static String generateUniqueId() {
        SecureRandom rng = new SecureRandom();
        StringBuilder sb = new StringBuilder(9);
        sb.append("PP-");
        for (int i = 0; i < 6; i++) {
            sb.append(ID_ALPHABET.charAt(rng.nextInt(ID_ALPHABET.length())));
        }
        return sb.toString();
    }

    public void saveSettings() {
        int modeIdx = 0;
        if (mode == GameMode.TWO_PLAYER) {
            modeIdx = 1;
        } else if (mode == GameMode.LAN_HOST || mode == GameMode.LAN_CLIENT) {
            modeIdx = 2;
        }
        prefs.edit()
                .putInt(KEY_MODE, modeIdx)
                .putInt(KEY_DIFFICULTY, difficulty.ordinal())
                .putInt(KEY_TARGET_SCORE, targetScore)
                .putBoolean(KEY_SOUND, soundEnabled)
                .putString(KEY_PLAYER_NAME, sanitizeName(playerName))
                .apply();
    }

    public static String sanitizeName(String raw) {
        if (raw == null) return "Player";
        String cleaned = raw.replace("|", "").replace("\n", "").replace("\r", "").trim();
        if (cleaned.isEmpty()) return "Player";
        if (cleaned.length() > 18) cleaned = cleaned.substring(0, 18);
        return cleaned;
    }

    public static String sanitizeUserId(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().toUpperCase().replaceAll("[^A-Z0-9\\-]", "");
        if (!cleaned.isEmpty() && !cleaned.startsWith("PP-") && cleaned.length() == 6) {
            cleaned = "PP-" + cleaned;
        }
        return cleaned;
    }

    public void recordMatchResult(boolean wonAgainstAi, int longestRally) {
        boolean changed = false;
        if (longestRally > bestRally) {
            bestRally = longestRally;
            changed = true;
        }
        if (wonAgainstAi) {
            aiWins++;
            changed = true;
        }
        if (changed) {
            prefs.edit()
                    .putInt(KEY_BEST_RALLY, bestRally)
                    .putInt(KEY_AI_WINS, aiWins)
                    .apply();
        }
    }
}
