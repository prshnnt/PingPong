package com.example.pingpong;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public class MainActivity extends Activity
        implements PingPongView.GameListener, PingPongView.LanSyncCallback, LanMultiplayerManager.Listener {

    private static final int TAB_ONLINE = 0;
    private static final int TAB_HOST_LAN = 1;
    private static final int TAB_JOIN_LAN = 2;

    private PingPongView gameView;
    private GameConfig config;
    private SoundEngine soundEngine;
    private LanMultiplayerManager lanManager;
    private RelayMultiplayerManager relayManager;
    private Vibrator vibrator;

    private View hudBar;
    private View menuOverlay;
    private View lanLobbyOverlay;
    private View pauseOverlay;
    private View gameoverOverlay;
    private View layoutDifficulty;

    private ImageButton btnPause;
    private ImageButton btnSound;
    private Button btnPlay;
    private Button btnRestart;

    private TextView tvMenuStats;
    private TextView tvControlsHint;
    private TextView btnModeAi;
    private TextView btnMode2p;
    private TextView btnModeLan;
    private TextView btnDiffEasy;
    private TextView btnDiffMedium;
    private TextView btnDiffHard;
    private TextView btnPts5;
    private TextView btnPts7;
    private TextView btnPts11;

    // Multiplayer Lobby views
    private EditText etPlayerName;
    private TextView tvMyUserId;
    private TextView btnTabOnline;
    private TextView btnTabHost;
    private TextView btnTabJoin;
    private View panelOnline;
    private View panelHost;
    private View panelJoin;

    // Online Relay Panel views
    private TextView tvRelayStatus;
    private EditText etSearchId;
    private View cardOnlineDuelRequest;
    private TextView tvOnlineChallengerInfo;
    private View cardOnlineWaiting;
    private TextView tvOnlineWaiting;
    private TextView tvOnlineListLabel;
    private LinearLayout listOnlineUsers;

    // LAN Panel views
    private TextView tvHostStatus;
    private TextView tvHostIp;
    private Button btnToggleServer;
    private View cardDuelRequest;
    private TextView tvChallengerInfo;
    private TextView tvJoinStatus;
    private LinearLayout listNearbyHosts;
    private View cardWaitingReply;
    private TextView tvWaitingReply;
    private EditText etDirectIp;

    // Game Over views
    private ImageView ivTrophy;
    private TextView tvWinnerTitle;
    private TextView tvFinalScore;
    private TextView tvMatchStats;

    private boolean activeMatchUsesRelay = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        config = new GameConfig(this);
        soundEngine = new SoundEngine();
        soundEngine.setEnabled(config.soundEnabled);
        lanManager = new LanMultiplayerManager(this);
        lanManager.setListener(this);
        relayManager = new RelayMultiplayerManager();
        relayManager.setListener(relayListener);
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);

        bindViews();
        wireListeners();
        etPlayerName.setText(config.playerName);
        tvMyUserId.setText(config.userId);
        refreshMenuUi();
        refreshSoundIcon();
        renderOnlineUsersEmpty();
        renderNearbyHostsEmpty();

        gameView.setSoundEngine(soundEngine);
        gameView.setGameListener(this);
        gameView.setLanSyncCallback(this);
        gameView.configure(config.mode, config.difficulty, config.targetScore);
        gameView.showMenuAttractMode();

        applyImmersiveFullscreen();
    }

    private void bindViews() {
        gameView = findViewById(R.id.game_view);
        hudBar = findViewById(R.id.hud_bar);
        menuOverlay = findViewById(R.id.menu_overlay);
        lanLobbyOverlay = findViewById(R.id.lan_lobby_overlay);
        pauseOverlay = findViewById(R.id.pause_overlay);
        gameoverOverlay = findViewById(R.id.gameover_overlay);
        layoutDifficulty = findViewById(R.id.layout_difficulty);

        btnPause = findViewById(R.id.btn_pause);
        btnSound = findViewById(R.id.btn_sound);
        btnPlay = findViewById(R.id.btn_play);
        btnRestart = findViewById(R.id.btn_restart);

        tvMenuStats = findViewById(R.id.tv_menu_stats);
        tvControlsHint = findViewById(R.id.tv_controls_hint);
        btnModeAi = findViewById(R.id.btn_mode_ai);
        btnMode2p = findViewById(R.id.btn_mode_2p);
        btnModeLan = findViewById(R.id.btn_mode_lan);
        btnDiffEasy = findViewById(R.id.btn_diff_easy);
        btnDiffMedium = findViewById(R.id.btn_diff_medium);
        btnDiffHard = findViewById(R.id.btn_diff_hard);
        btnPts5 = findViewById(R.id.btn_pts_5);
        btnPts7 = findViewById(R.id.btn_pts_7);
        btnPts11 = findViewById(R.id.btn_pts_11);

        etPlayerName = findViewById(R.id.et_player_name);
        tvMyUserId = findViewById(R.id.tv_my_user_id);
        btnTabOnline = findViewById(R.id.btn_tab_online);
        btnTabHost = findViewById(R.id.btn_tab_host);
        btnTabJoin = findViewById(R.id.btn_tab_join);
        panelOnline = findViewById(R.id.panel_online);
        panelHost = findViewById(R.id.panel_host);
        panelJoin = findViewById(R.id.panel_join);

        tvRelayStatus = findViewById(R.id.tv_relay_status);
        etSearchId = findViewById(R.id.et_search_id);
        cardOnlineDuelRequest = findViewById(R.id.card_online_duel_request);
        tvOnlineChallengerInfo = findViewById(R.id.tv_online_challenger_info);
        cardOnlineWaiting = findViewById(R.id.card_online_waiting);
        tvOnlineWaiting = findViewById(R.id.tv_online_waiting);
        tvOnlineListLabel = findViewById(R.id.tv_online_list_label);
        listOnlineUsers = findViewById(R.id.list_online_users);

        tvHostStatus = findViewById(R.id.tv_host_status);
        tvHostIp = findViewById(R.id.tv_host_ip);
        btnToggleServer = findViewById(R.id.btn_toggle_server);
        cardDuelRequest = findViewById(R.id.card_duel_request);
        tvChallengerInfo = findViewById(R.id.tv_challenger_info);
        tvJoinStatus = findViewById(R.id.tv_join_status);
        listNearbyHosts = findViewById(R.id.list_nearby_hosts);
        cardWaitingReply = findViewById(R.id.card_waiting_reply);
        tvWaitingReply = findViewById(R.id.tv_waiting_reply);
        etDirectIp = findViewById(R.id.et_direct_ip);

        ivTrophy = findViewById(R.id.iv_trophy);
        tvWinnerTitle = findViewById(R.id.tv_winner_title);
        tvFinalScore = findViewById(R.id.tv_final_score);
        tvMatchStats = findViewById(R.id.tv_match_stats);
    }

    private void wireListeners() {
        btnModeAi.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.mode = GameConfig.GameMode.VS_AI;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnMode2p.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.mode = GameConfig.GameMode.TWO_PLAYER;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnModeLan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.mode = GameConfig.GameMode.LAN_HOST;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnDiffEasy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.difficulty = GameConfig.Difficulty.EASY;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnDiffMedium.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.difficulty = GameConfig.Difficulty.MEDIUM;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnDiffHard.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.difficulty = GameConfig.Difficulty.HARD;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnPts5.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.targetScore = 5;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnPts7.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.targetScore = 7;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnPts11.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.targetScore = 11;
                config.saveSettings();
                refreshMenuUi();
            }
        });

        btnPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isMultiplayerModeSelected()) {
                    openMultiplayerLobby();
                } else {
                    startLocalMatch();
                }
            }
        });

        // Lobby Header & Copy Unique ID
        findViewById(R.id.btn_lan_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeLobbyToMenu();
            }
        });

        findViewById(R.id.btn_copy_id).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Ping Pong ID", config.userId));
                    Toast.makeText(MainActivity.this, "Copied ID: " + config.userId, Toast.LENGTH_SHORT).show();
                }
            }
        });

        // 3 Lobby Tabs
        btnTabOnline.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectLobbyTab(TAB_ONLINE);
            }
        });

        btnTabHost.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectLobbyTab(TAB_HOST_LAN);
            }
        });

        btnTabJoin.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectLobbyTab(TAB_JOIN_LAN);
            }
        });

        // Online Relay Panel Controls
        findViewById(R.id.btn_search_duel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String targetId = GameConfig.sanitizeUserId(etSearchId.getText().toString());
                if (targetId.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Enter a player's Unique ID", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (targetId.equals(config.userId)) {
                    Toast.makeText(MainActivity.this, "That's your own ID!", Toast.LENGTH_SHORT).show();
                    return;
                }
                initiateOnlineDuel(targetId, targetId);
            }
        });

        findViewById(R.id.btn_online_accept).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                savePlayerNameFromInput();
                relayManager.updateProfile(config.playerName, config.targetScore);
                cardOnlineDuelRequest.setVisibility(View.GONE);
                relayManager.acceptPendingDuel();
            }
        });

        findViewById(R.id.btn_online_decline).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cardOnlineDuelRequest.setVisibility(View.GONE);
                relayManager.declinePendingDuel();
            }
        });

        findViewById(R.id.btn_online_cancel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cardOnlineWaiting.setVisibility(View.GONE);
                relayManager.cancelOutgoingDuel();
            }
        });

        // LAN Host / Join Controls
        btnToggleServer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                savePlayerNameFromInput();
                if (lanManager.isServerRunning()) {
                    lanManager.stopAll();
                    resetHostPanelUi();
                } else {
                    tvHostStatus.setText("Starting local server...");
                    btnToggleServer.setText(R.string.lan_stop_server);
                    lanManager.startHosting(config.playerName, config.targetScore);
                }
            }
        });

        findViewById(R.id.btn_accept_duel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cardDuelRequest.setVisibility(View.GONE);
                lanManager.acceptPendingDuel();
            }
        });

        findViewById(R.id.btn_decline_duel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cardDuelRequest.setVisibility(View.GONE);
                lanManager.declinePendingDuel();
            }
        });

        findViewById(R.id.btn_cancel_duel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cardWaitingReply.setVisibility(View.GONE);
                lanManager.leaveMatch();
                lanManager.startDiscovery();
            }
        });

        findViewById(R.id.btn_direct_duel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String raw = etDirectIp.getText().toString().trim();
                if (raw.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Enter the host's IP address", Toast.LENGTH_SHORT).show();
                    return;
                }
                String ip = raw;
                int port = LanMultiplayerManager.DEFAULT_TCP_PORT;
                if (raw.contains(":")) {
                    String[] parts = raw.split(":", 2);
                    ip = parts[0].trim();
                    try {
                        port = Integer.parseInt(parts[1].trim());
                    } catch (Exception ignored) {
                    }
                }
                initiateLanDuelRequest(ip, port, ip);
            }
        });

        // In-game HUD & Overlays
        btnPause.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openPauseMenu();
            }
        });

        btnSound.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                config.soundEnabled = !config.soundEnabled;
                config.saveSettings();
                soundEngine.setEnabled(config.soundEnabled);
                refreshSoundIcon();
            }
        });

        findViewById(R.id.btn_resume).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pauseOverlay.setVisibility(View.GONE);
                hudBar.setVisibility(View.VISIBLE);
                gameView.resumeGame();
            }
        });

        btnRestart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isMultiplayerModeSelected()) {
                    returnToMenu();
                } else {
                    startLocalMatch();
                }
            }
        });

        findViewById(R.id.btn_pause_menu).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                returnToMenu();
            }
        });

        findViewById(R.id.btn_rematch).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isMultiplayerModeSelected()) {
                    if (activeMatchUsesRelay && relayManager.isConnected() && relayManager.isInMatch()) {
                        relayManager.sendRematch();
                        startNetworkMatchSession(true, relayManager.isHost(), relayManager.getOpponentName(), config.targetScore);
                    } else if (!activeMatchUsesRelay && lanManager.isConnected()) {
                        lanManager.sendRematch();
                        startNetworkMatchSession(false, lanManager.isHost(), lanManager.getOpponentName(), config.targetScore);
                    } else {
                        Toast.makeText(MainActivity.this, "Not connected to opponent", Toast.LENGTH_SHORT).show();
                        returnToMenu();
                    }
                } else {
                    startLocalMatch();
                }
            }
        });

        findViewById(R.id.btn_gameover_menu).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                returnToMenu();
            }
        });
    }

    private boolean isMultiplayerModeSelected() {
        return config.mode == GameConfig.GameMode.LAN_HOST || config.mode == GameConfig.GameMode.LAN_CLIENT;
    }

    private void savePlayerNameFromInput() {
        config.playerName = GameConfig.sanitizeName(etPlayerName.getText().toString());
        etPlayerName.setText(config.playerName);
        config.saveSettings();
    }

    private void openMultiplayerLobby() {
        menuOverlay.setVisibility(View.GONE);
        lanLobbyOverlay.setVisibility(View.VISIBLE);
        selectLobbyTab(TAB_ONLINE);
    }

    private void closeLobbyToMenu() {
        hideKeyboardAndFocus();
        savePlayerNameFromInput();
        lanManager.stopAll();
        relayManager.disconnect();
        resetHostPanelUi();
        cardWaitingReply.setVisibility(View.GONE);
        cardOnlineDuelRequest.setVisibility(View.GONE);
        cardOnlineWaiting.setVisibility(View.GONE);
        lanLobbyOverlay.setVisibility(View.GONE);
        refreshMenuUi();
        menuOverlay.setVisibility(View.VISIBLE);
        applyImmersiveFullscreen();
    }

    private void selectLobbyTab(int tab) {
        stylePill(btnTabOnline, tab == TAB_ONLINE);
        stylePill(btnTabHost, tab == TAB_HOST_LAN);
        stylePill(btnTabJoin, tab == TAB_JOIN_LAN);

        panelOnline.setVisibility(tab == TAB_ONLINE ? View.VISIBLE : View.GONE);
        panelHost.setVisibility(tab == TAB_HOST_LAN ? View.VISIBLE : View.GONE);
        panelJoin.setVisibility(tab == TAB_JOIN_LAN ? View.VISIBLE : View.GONE);

        if (tab == TAB_ONLINE) {
            lanManager.stopAll();
            resetHostPanelUi();
            cardWaitingReply.setVisibility(View.GONE);
            savePlayerNameFromInput();
            if (!relayManager.isConnected()) {
                tvRelayStatus.setText("Connecting to public relay server...");
                renderOnlineUsersEmpty();
                relayManager.connect(config.userId, config.playerName, config.targetScore);
            } else {
                tvRelayStatus.setText("Online via " + relayManager.getActiveBroker());
                relayManager.updateProfile(config.playerName, config.targetScore);
            }
        } else if (tab == TAB_HOST_LAN) {
            relayManager.disconnect();
            lanManager.stopDiscovery();
            cardWaitingReply.setVisibility(View.GONE);
            cardOnlineDuelRequest.setVisibility(View.GONE);
            cardOnlineWaiting.setVisibility(View.GONE);
        } else {
            relayManager.disconnect();
            if (lanManager.isServerRunning()) {
                lanManager.stopAll();
                resetHostPanelUi();
            }
            cardOnlineDuelRequest.setVisibility(View.GONE);
            cardOnlineWaiting.setVisibility(View.GONE);
            tvJoinStatus.setText("Scanning Wi-Fi / hotspot for nearby hosts...");
            renderNearbyHostsEmpty();
            lanManager.startDiscovery();
        }
    }

    private void resetHostPanelUi() {
        tvHostStatus.setText("Start your local server so nearby players on the same Wi-Fi or hotspot can send you a duel request.");
        tvHostIp.setVisibility(View.GONE);
        tvHostIp.setText("");
        cardDuelRequest.setVisibility(View.GONE);
        btnToggleServer.setText(R.string.lan_start_server);
    }

    private void initiateOnlineDuel(String targetUserId, String displayLabel) {
        if (!relayManager.isConnected()) {
            Toast.makeText(this, "Still connecting to public relay...", Toast.LENGTH_SHORT).show();
            return;
        }
        hideKeyboardAndFocus();
        savePlayerNameFromInput();
        relayManager.updateProfile(config.playerName, config.targetScore);
        tvOnlineWaiting.setText("Duel request sent to " + displayLabel + "...");
        cardOnlineWaiting.setVisibility(View.VISIBLE);
        relayManager.sendDuelRequest(targetUserId, config.targetScore);
    }

    private void initiateLanDuelRequest(String hostIp, int port, String label) {
        hideKeyboardAndFocus();
        savePlayerNameFromInput();
        tvWaitingReply.setText("Duel request sent to " + label + "...");
        cardWaitingReply.setVisibility(View.VISIBLE);
        lanManager.sendDuelRequest(hostIp, port, config.playerName);
    }

    private void startLocalMatch() {
        activeMatchUsesRelay = false;
        lanManager.stopAll();
        relayManager.disconnect();
        menuOverlay.setVisibility(View.GONE);
        lanLobbyOverlay.setVisibility(View.GONE);
        pauseOverlay.setVisibility(View.GONE);
        gameoverOverlay.setVisibility(View.GONE);
        hudBar.setVisibility(View.VISIBLE);
        btnRestart.setVisibility(View.VISIBLE);
        gameView.setOnlineSplitAuthority(false, false);
        gameView.configure(config.mode, config.difficulty, config.targetScore);
        gameView.startNewMatch();
    }

    private void startNetworkMatchSession(boolean viaRelay, boolean asHost, String opponentName, int targetPts) {
        hideKeyboardAndFocus();
        activeMatchUsesRelay = viaRelay;
        config.mode = asHost ? GameConfig.GameMode.LAN_HOST : GameConfig.GameMode.LAN_CLIENT;
        config.targetScore = targetPts;
        menuOverlay.setVisibility(View.GONE);
        lanLobbyOverlay.setVisibility(View.GONE);
        pauseOverlay.setVisibility(View.GONE);
        gameoverOverlay.setVisibility(View.GONE);
        hudBar.setVisibility(View.VISIBLE);
        btnRestart.setVisibility(View.GONE);

        gameView.setOnlineSplitAuthority(viaRelay, asHost);
        gameView.configure(config.mode, config.difficulty, targetPts);
        gameView.setPlayerLabels(config.playerName, opponentName);
        gameView.startNewMatch();
        applyImmersiveFullscreen();
    }

    private void hideKeyboardAndFocus() {
        View focus = getCurrentFocus();
        if (focus != null) {
            focus.clearFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            }
        }
    }

    private void openPauseMenu() {
        GameConfig.GameState s = gameView.getGameState();
        if (s == GameConfig.GameState.PLAYING || s == GameConfig.GameState.SERVING) {
            if (!isMultiplayerModeSelected()) {
                gameView.pauseGame();
            }
            hudBar.setVisibility(View.GONE);
            pauseOverlay.setVisibility(View.VISIBLE);
        }
    }

    private void returnToMenu() {
        if (activeMatchUsesRelay) {
            relayManager.leaveMatch();
            relayManager.disconnect();
        }
        lanManager.leaveMatch();
        lanManager.stopAll();
        activeMatchUsesRelay = false;
        resetHostPanelUi();
        cardOnlineDuelRequest.setVisibility(View.GONE);
        cardOnlineWaiting.setVisibility(View.GONE);
        pauseOverlay.setVisibility(View.GONE);
        gameoverOverlay.setVisibility(View.GONE);
        lanLobbyOverlay.setVisibility(View.GONE);
        hudBar.setVisibility(View.GONE);
        refreshMenuUi();
        menuOverlay.setVisibility(View.VISIBLE);
        gameView.showMenuAttractMode();
    }

    private void refreshMenuUi() {
        boolean isAi = config.mode == GameConfig.GameMode.VS_AI;
        boolean is2p = config.mode == GameConfig.GameMode.TWO_PLAYER;
        boolean isMulti = isMultiplayerModeSelected();

        stylePill(btnModeAi, isAi);
        stylePill(btnMode2p, is2p);
        stylePill(btnModeLan, isMulti);

        layoutDifficulty.setVisibility(isAi ? View.VISIBLE : View.GONE);
        stylePill(btnDiffEasy, config.difficulty == GameConfig.Difficulty.EASY);
        stylePill(btnDiffMedium, config.difficulty == GameConfig.Difficulty.MEDIUM);
        stylePill(btnDiffHard, config.difficulty == GameConfig.Difficulty.HARD);

        stylePill(btnPts5, config.targetScore == 5);
        stylePill(btnPts7, config.targetScore == 7);
        stylePill(btnPts11, config.targetScore == 11);

        if (isMulti) {
            tvControlsHint.setText(R.string.controls_hint_multi);
            btnPlay.setText(R.string.btn_open_lobby);
        } else if (is2p) {
            tvControlsHint.setText(R.string.controls_hint_2p);
            btnPlay.setText(R.string.btn_play);
        } else {
            tvControlsHint.setText(R.string.controls_hint_1p);
            btnPlay.setText(R.string.btn_play);
        }
        tvMenuStats.setText("Best Rally: " + config.bestRally + "  •  AI Wins: " + config.aiWins);
    }

    private void stylePill(TextView pill, boolean selected) {
        pill.setBackgroundResource(selected ? R.drawable.bg_pill_selected : R.drawable.bg_pill_unselected);
        pill.setTextColor(getColor(selected ? R.color.on_primary : R.color.text_primary));
    }

    private void refreshSoundIcon() {
        btnSound.setImageResource(config.soundEnabled ? R.drawable.ic_sound_on : R.drawable.ic_sound_off);
    }

    private void renderOnlineUsersEmpty() {
        listOnlineUsers.removeAllViews();
        TextView empty = new TextView(this);
        empty.setText("No other players online right now.\nShare your Unique ID (" + config.userId + ") with a friend so they can duel you!");
        empty.setTextColor(getColor(R.color.text_secondary));
        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        empty.setGravity(Gravity.CENTER);
        int pad = dp(16);
        empty.setPadding(pad, pad, pad, pad);
        listOnlineUsers.addView(empty);
    }

    private void renderNearbyHostsEmpty() {
        listNearbyHosts.removeAllViews();
        TextView empty = new TextView(this);
        empty.setText("No servers found yet.\nMake sure both phones are on the same Wi-Fi or mobile hotspot and one player tapped Start Server.");
        empty.setTextColor(getColor(R.color.text_secondary));
        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        empty.setGravity(Gravity.CENTER);
        int pad = dp(18);
        empty.setPadding(pad, pad, pad, pad);
        listNearbyHosts.addView(empty);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // -------------------- PingPongView.LanSyncCallback --------------------

    @Override
    public void onHostStateReady(LanMultiplayerManager.StateSnapshot snapshot) {
        if (!activeMatchUsesRelay && lanManager != null && lanManager.isConnected()) {
            lanManager.sendGameState(snapshot);
        }
    }

    @Override
    public void onLocalPaddleMoved(float normX) {
        if (activeMatchUsesRelay) {
            if (relayManager != null && relayManager.isConnected() && relayManager.isInMatch()) {
                relayManager.sendPaddlePosition(normX);
            }
        } else if (lanManager != null && lanManager.isConnected() && !lanManager.isHost()) {
            lanManager.sendPaddlePosition(normX);
        }
    }

    @Override
    public void onOnlineServeStarted(float angleDeg, boolean serveToMe) {
        if (activeMatchUsesRelay && relayManager != null && relayManager.isConnected() && relayManager.isInMatch()) {
            relayManager.sendServeEvent(angleDeg, serveToMe);
        }
    }

    @Override
    public void onOnlineLocalPaddleHit(float normX, float normVx, float normVy, float normSpin, int rally) {
        if (activeMatchUsesRelay && relayManager != null && relayManager.isConnected() && relayManager.isInMatch()) {
            relayManager.sendPaddleHitEvent(normX, normVx, normVy, normSpin, rally);
        }
    }

    @Override
    public void onOnlineLocalMissed() {
        if (activeMatchUsesRelay && relayManager != null && relayManager.isConnected() && relayManager.isInMatch()) {
            relayManager.sendSelfMissedEvent();
        }
    }

    // -------------------- RelayMultiplayerManager.Listener --------------------

    private final RelayMultiplayerManager.Listener relayListener = new RelayMultiplayerManager.Listener() {
        @Override
        public void onRelayConnected(String brokerHost) {
            tvRelayStatus.setText("Online via " + brokerHost);
        }

        @Override
        public void onRelayError(String message) {
            tvRelayStatus.setText(message);
        }

        @Override
        public void onOnlineUsersChanged(List<RelayMultiplayerManager.OnlineUser> users) {
            if (users == null || users.isEmpty()) {
                tvOnlineListLabel.setText("ONLINE PLAYERS ON RELAY (0)");
                renderOnlineUsersEmpty();
                return;
            }
            tvOnlineListLabel.setText("ONLINE PLAYERS ON RELAY (" + users.size() + ")");
            listOnlineUsers.removeAllViews();

            for (final RelayMultiplayerManager.OnlineUser u : users) {
                LinearLayout row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackgroundResource(R.drawable.bg_pill_unselected);
                row.setPadding(dp(12), dp(9), dp(12), dp(9));
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                );
                rp.bottomMargin = dp(8);
                row.setLayoutParams(rp);

                LinearLayout col = new LinearLayout(MainActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                TextView nameTv = new TextView(MainActivity.this);
                nameTv.setText(u.name);
                nameTv.setTextColor(getColor(R.color.text_primary));
                nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                nameTv.setTypeface(null, android.graphics.Typeface.BOLD);

                TextView idTv = new TextView(MainActivity.this);
                idTv.setText(u.userId + (u.busy ? "  •  In Match" : "  •  " + u.targetScore + " pts"));
                idTv.setTextColor(getColor(u.busy ? R.color.secondary : R.color.text_secondary));
                idTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);

                col.addView(nameTv);
                col.addView(idTv);

                TextView btn = new TextView(MainActivity.this);
                btn.setText(u.busy ? "BUSY" : getString(R.string.lan_send_duel));
                btn.setBackgroundResource(u.busy ? R.drawable.bg_btn_secondary : R.drawable.bg_pill_selected);
                btn.setTextColor(getColor(u.busy ? R.color.text_secondary : R.color.on_primary));
                btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                btn.setTypeface(null, android.graphics.Typeface.BOLD);
                btn.setGravity(Gravity.CENTER);
                btn.setPadding(dp(11), dp(8), dp(11), dp(8));
                if (!u.busy) {
                    btn.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            initiateOnlineDuel(u.userId, u.name + " (" + u.userId + ")");
                        }
                    });
                }

                row.addView(col);
                row.addView(btn);
                listOnlineUsers.addView(row);
            }
        }

        @Override
        public void onIncomingDuelRequest(String challengerId, String challengerName, int targetScore) {
            onHapticFeedback(true);
            tvOnlineChallengerInfo.setText(challengerName + " (" + challengerId + ") wants to duel (" + targetScore + " pts)!");
            cardOnlineDuelRequest.setVisibility(View.VISIBLE);
        }

        @Override
        public void onIncomingDuelCancelled(String challengerId) {
            cardOnlineDuelRequest.setVisibility(View.GONE);
            Toast.makeText(MainActivity.this, "Duel request cancelled", Toast.LENGTH_SHORT).show();
        }

        @Override
        public void onDuelAccepted(boolean isHost, String opponentId, String opponentName, int targetScore) {
            cardOnlineDuelRequest.setVisibility(View.GONE);
            cardOnlineWaiting.setVisibility(View.GONE);
            Toast.makeText(MainActivity.this, "Online duel started vs " + opponentName + "!", Toast.LENGTH_SHORT).show();
            startNetworkMatchSession(true, isHost, opponentName, targetScore);
        }

        @Override
        public void onDuelDeclined(String reason) {
            cardOnlineWaiting.setVisibility(View.GONE);
            Toast.makeText(MainActivity.this, reason, Toast.LENGTH_LONG).show();
        }

        @Override
        public void onRemotePaddleUpdate(float normX) {
            gameView.onRemotePaddleNormalized(normX);
        }

        @Override
        public void onRemoteReady() {
            gameView.onRemoteReadyReceived();
        }

        @Override
        public void onRemoteServe(float angleDeg, boolean serveTowardsMe) {
            gameView.onRemoteServeReceived(angleDeg, serveTowardsMe);
        }

        @Override
        public void onRemotePaddleHit(float normX, float normVx, float normVy, float normSpin, int rally) {
            gameView.onRemoteHitReceived(normX, normVx, normVy, normSpin, rally);
        }

        @Override
        public void onRemoteMissed() {
            gameView.onRemoteMissedReceived();
        }

        @Override
        public void onRematchRequested(String opponentName) {
            Toast.makeText(MainActivity.this, opponentName + " started a rematch!", Toast.LENGTH_SHORT).show();
            startNetworkMatchSession(true, relayManager.isHost(), opponentName, config.targetScore);
        }

        @Override
        public void onOpponentLeft(String reason) {
            Toast.makeText(MainActivity.this, reason, Toast.LENGTH_LONG).show();
            if (gameView.getGameState() != GameConfig.GameState.MENU) {
                returnToMenu();
            }
        }
    };

    // -------------------- LanMultiplayerManager.Listener --------------------

    @Override
    public void onServerStarted(String localIp, int port) {
        tvHostStatus.setText("Server live! Nearby players on the same network can now see you and send a duel request.");
        tvHostIp.setText("Server IP: " + localIp + ":" + port);
        tvHostIp.setVisibility(View.VISIBLE);
        btnToggleServer.setText(R.string.lan_stop_server);
    }

    @Override
    public void onServerError(String message) {
        tvHostStatus.setText(message);
        tvHostIp.setVisibility(View.GONE);
        btnToggleServer.setText(R.string.lan_start_server);
    }

    @Override
    public void onNearbyHostsChanged(List<LanMultiplayerManager.HostInfo> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            tvJoinStatus.setText("Scanning Wi-Fi / hotspot for nearby hosts...");
            renderNearbyHostsEmpty();
            return;
        }

        tvJoinStatus.setText("Found " + hosts.size() + " nearby server" + (hosts.size() == 1 ? "" : "s") + ":");
        listNearbyHosts.removeAllViews();

        for (final LanMultiplayerManager.HostInfo host : hosts) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(R.drawable.bg_pill_unselected);
            int padH = dp(12);
            int padV = dp(10);
            row.setPadding(padH, padV, padH, padV);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
            );
            rowParams.bottomMargin = dp(8);
            row.setLayoutParams(rowParams);

            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);
            infoCol.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView nameTv = new TextView(this);
            nameTv.setText(host.hostName);
            nameTv.setTextColor(getColor(R.color.text_primary));
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            nameTv.setTypeface(null, android.graphics.Typeface.BOLD);

            TextView metaTv = new TextView(this);
            metaTv.setText(host.ip + "  •  " + host.targetScore + " pts");
            metaTv.setTextColor(getColor(R.color.text_secondary));
            metaTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);

            infoCol.addView(nameTv);
            infoCol.addView(metaTv);

            TextView duelBtn = new TextView(this);
            duelBtn.setText(R.string.lan_send_duel);
            duelBtn.setBackgroundResource(R.drawable.bg_pill_selected);
            duelBtn.setTextColor(getColor(R.color.on_primary));
            duelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            duelBtn.setTypeface(null, android.graphics.Typeface.BOLD);
            duelBtn.setGravity(Gravity.CENTER);
            duelBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
            duelBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    initiateLanDuelRequest(host.ip, host.port, host.hostName);
                }
            });

            row.addView(infoCol);
            row.addView(duelBtn);
            listNearbyHosts.addView(row);
        }
    }

    @Override
    public void onIncomingDuelRequest(String challengerName, String challengerIp) {
        onHapticFeedback(true);
        tvChallengerInfo.setText(challengerName + " (" + challengerIp + ") sent a duel request!");
        cardDuelRequest.setVisibility(View.VISIBLE);
    }

    @Override
    public void onDuelAccepted(boolean isHost, String opponentName, int targetScore) {
        cardDuelRequest.setVisibility(View.GONE);
        cardWaitingReply.setVisibility(View.GONE);
        Toast.makeText(this, "Duel started vs " + opponentName + "!", Toast.LENGTH_SHORT).show();
        startNetworkMatchSession(false, isHost, opponentName, targetScore);
    }

    @Override
    public void onDuelDeclined(String reason) {
        cardWaitingReply.setVisibility(View.GONE);
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show();
    }

    @Override
    public void onRemotePaddleUpdate(float normX) {
        gameView.onRemotePaddleNormalized(normX);
    }

    @Override
    public void onRemoteStateUpdate(LanMultiplayerManager.StateSnapshot snapshot) {
        gameView.onRemoteStateSnapshot(snapshot);
    }

    @Override
    public void onRematchRequested(String opponentName) {
        Toast.makeText(this, opponentName + " started a rematch!", Toast.LENGTH_SHORT).show();
        startNetworkMatchSession(false, lanManager.isHost(), opponentName, config.targetScore);
    }

    @Override
    public void onDisconnected(String reason) {
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show();
        if (gameView.getGameState() != GameConfig.GameState.MENU) {
            returnToMenu();
        }
    }

    // -------------------- PingPongView.GameListener --------------------

    @Override
    public void onGameOver(final boolean bottomWon, final int bottomScore, final int topScore,
                           final int longestRally, final int totalHits) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                boolean wonVsAi = config.mode == GameConfig.GameMode.VS_AI && bottomWon;
                config.recordMatchResult(wonVsAi, longestRally);

                hudBar.setVisibility(View.GONE);
                if (config.mode == GameConfig.GameMode.VS_AI) {
                    tvWinnerTitle.setText(bottomWon ? "YOU WIN" : "AI WINS");
                } else if (config.mode == GameConfig.GameMode.TWO_PLAYER) {
                    tvWinnerTitle.setText(bottomWon ? "PLAYER 1 WINS" : "PLAYER 2 WINS");
                } else {
                    String opp = activeMatchUsesRelay ? relayManager.getOpponentName() : lanManager.getOpponentName();
                    tvWinnerTitle.setText(bottomWon ? "YOU WIN" : (opp.toUpperCase() + " WINS"));
                }
                ivTrophy.setColorFilter(getColor(bottomWon ? R.color.primary : R.color.secondary));
                tvFinalScore.setText(bottomScore + "  -  " + topScore);
                tvMatchStats.setText("Longest Rally: " + longestRally
                        + "  •  Total Hits: " + totalHits
                        + "\nAll-Time Best Rally: " + config.bestRally);
                gameoverOverlay.setVisibility(View.VISIBLE);
            }
        });
    }

    @Override
    public void onHapticFeedback(boolean strong) {
        if (vibrator == null || !vibrator.hasVibrator()) return;
        try {
            long ms = strong ? 32L : 10L;
            int amp = strong ? 180 : 70;
            vibrator.vibrate(VibrationEffect.createOneShot(ms, amp));
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        gameView.startLoop();
    }

    @Override
    protected void onPause() {
        super.onPause();
        GameConfig.GameState s = gameView.getGameState();
        if (!isMultiplayerModeSelected() && (s == GameConfig.GameState.PLAYING || s == GameConfig.GameState.SERVING)) {
            openPauseMenu();
        }
        gameView.stopLoop();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (relayManager != null) {
            relayManager.disconnect();
        }
        if (lanManager != null) {
            lanManager.stopAll();
        }
        if (soundEngine != null) {
            soundEngine.release();
        }
    }

    @Override
    public void onBackPressed() {
        if (lanLobbyOverlay.getVisibility() == View.VISIBLE) {
            closeLobbyToMenu();
            return;
        }
        GameConfig.GameState s = gameView.getGameState();
        if (s == GameConfig.GameState.PLAYING || s == GameConfig.GameState.SERVING) {
            openPauseMenu();
        } else if (s == GameConfig.GameState.PAUSED) {
            pauseOverlay.setVisibility(View.GONE);
            hudBar.setVisibility(View.VISIBLE);
            gameView.resumeGame();
        } else if (s == GameConfig.GameState.GAME_OVER) {
            returnToMenu();
        } else {
            super.onBackPressed();
        }
    }

    private void applyImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            @SuppressWarnings("deprecation")
            int flags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }
}
