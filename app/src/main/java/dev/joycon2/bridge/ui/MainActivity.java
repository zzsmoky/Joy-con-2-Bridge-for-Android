package dev.joycon2.bridge.ui;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.content.ContextCompat;
import androidx.core.os.LocaleListCompat;
import androidx.core.view.WindowCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import dev.joycon2.bridge.R;
import dev.joycon2.bridge.ble.JoyCon2BleController;
import dev.joycon2.bridge.model.BridgeMode;
import dev.joycon2.bridge.model.BridgeStage;
import dev.joycon2.bridge.model.BridgeState;
import dev.joycon2.bridge.service.JoyCon2BridgeService;
import dev.joycon2.bridge.util.AppLocaleHelper;

/**
 * Material Design 3 control center and embedded offline HTML5 Gamepad Tester for Joy-Con 2 Bridge.
 */
public final class MainActivity extends AppCompatActivity implements JoyCon2BridgeService.Listener {
    private static final int REQUEST_PERMISSIONS = 8301;
    private static final int MENU_LANGUAGE_ID = 101;
    private static final int MENU_EXIT_ID = 102;
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final String SHIZUKU_DOWNLOAD_URL = "https://shizuku.rikka.app/";
    private static final String TESTER_HOST = "tester.local";
    private static final String TESTER_URL = "https://" + TESTER_HOST + "/index.html";

    private JoyCon2BridgeService bridgeService;
    private boolean bound;
    private boolean visible;
    private boolean renderingUi;
    private boolean testerLoaded;
    private boolean shizukuPromptShown;
    private AlertDialog shizukuDialog;

    private View bridgeTab;
    private View testerTab;
    private BottomNavigationView bottomNav;
    private WebView testerWebView;
    private TextView testerLiveMetrics;
    private MaterialButtonToggleGroup testerModeToggle;

    private TextView heroStageTitle;
    private TextView heroDetail;
    private View leftDot;
    private View rightDot;
    private TextView leftMetrics;
    private TextView rightMetrics;
    private MaterialButton rescanButton;
    private MaterialButton vibrateButton;
    private MaterialButton openShizukuButton;
    private MaterialButton grantBleButton;

    private MaterialCardView combinedCard;
    private MaterialCardView dualCard;
    private MaterialButton combinedModeButton;
    private MaterialButton dualModeButton;

    private MaterialSwitch swapABSwitch;
    private MaterialSwitch swapXYSwitch;
    private MaterialSwitch dualLeftABSwitch;
    private MaterialSwitch dualLeftXYSwitch;
    private MaterialSwitch dualRightABSwitch;
    private MaterialSwitch dualRightXYSwitch;

    private TextView deadzoneBadge;
    private MaterialButtonToggleGroup deadzoneToggle;
    private TextView envBatteryStatus;
    private MaterialButton envBatteryButton;
    private TextView envBleScanStatus;
    private MaterialButton envBleScanButton;
    private MaterialButton openWifiButton;
    private MaterialButton openBluetoothButton;

    private TextView deepSleepBadge;
    private MaterialButtonToggleGroup deepSleepToggle;
    private MaterialSwitch wakeScreenSwitch;
    private MaterialSwitch wakeBeaconSwitch;
    private MaterialButton wakeBeaconNowButton;

    private TextView diagMeta;
    private TextView diagLogs;

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            bridgeService = ((JoyCon2BridgeService.LocalBinder) binder).service();
            if (visible) {
                bridgeService.ensureRunning();
                bridgeService.setListener(MainActivity.this);
                bridgeService.refreshLocalizedState();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bridgeService = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        applySystemBars();
        setContentView(R.layout.activity_main);

        bindViews();
        configureToolbar();
        configureControls();
        configureBottomNav();
        configureTesterWebView();

        requestMissingRuntimePermissions();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        startForegroundService(
                new Intent(this, JoyCon2BridgeService.class)
                        .setAction(JoyCon2BridgeService.ACTION_START)
        );
        if (!bound) {
            bound = bindService(
                    new Intent(this, JoyCon2BridgeService.class),
                    serviceConnection,
                    Context.BIND_AUTO_CREATE
            );
        } else if (bridgeService != null) {
            bridgeService.ensureRunning();
            bridgeService.setListener(this);
            bridgeService.refreshLocalizedState();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshEnvironmentHealth();
        if (bridgeService != null) {
            bridgeService.retryShizukuIfNeeded();
        }
    }

    @Override
    protected void onStop() {
        visible = false;
        if (bridgeService != null) {
            bridgeService.clearListener(this);
        }
        if (bound) {
            unbindService(serviceConnection);
            bound = false;
        }
        bridgeService = null;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        dismissShizukuPrompt();
        if (bridgeService != null) {
            bridgeService.clearListener(this);
        }
        if (bound) {
            unbindService(serviceConnection);
            bound = false;
        }
        if (testerWebView != null) {
            testerWebView.destroy();
            testerWebView = null;
        }
        bridgeService = null;
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applySystemBars();
        syncWebViewTheme();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // Keep hardware gamepad button events (especially B/D-Pad) inside the embedded tester
        // so Android never converts BTN_B into a Back press that closes the app while testing.
        if (testerTab.getVisibility() == View.VISIBLE
                && testerWebView != null
                && isGamepadEvent(event)) {
            if (!testerWebView.hasFocus()) {
                testerWebView.requestFocus();
            }
            testerWebView.dispatchKeyEvent(event);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (testerTab.getVisibility() == View.VISIBLE
                && testerWebView != null
                && (ev.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            if (!testerWebView.hasFocus()) {
                testerWebView.requestFocus();
            }
            testerWebView.dispatchGenericMotionEvent(ev);
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            @NonNull String[] permissions,
            @NonNull int[] grantResults
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS) {
            if (JoyCon2BleController.hasBlePermissions(this)) {
                if (bridgeService != null) {
                    bridgeService.onBlePermissionsGranted();
                }
            } else {
                Toast.makeText(this, R.string.toast_ble_permission_required, Toast.LENGTH_LONG)
                        .show();
            }
        }
    }

    @Override
    public void onStateChanged(BridgeState state) {
        heroStageTitle.setText(stageTitle(state.stage(), state.mode()));
        heroStageTitle.setTextColor(stageColor(state.stage()));
        heroDetail.setText(state.detail());

        tintDot(leftDot, state.leftConnected(), state.bleScanning());
        tintDot(rightDot, state.rightConnected(), state.bleScanning());
        leftMetrics.setText(state.leftStatus());
        rightMetrics.setText(state.rightStatus());
        boolean shizukuStopped = state.stage() == BridgeStage.SHIZUKU_STOPPED;
        openShizukuButton.setVisibility(shizukuStopped ? View.VISIBLE : View.GONE);
        if (shizukuStopped) {
            openShizukuButton.setText(isShizukuInstalled()
                    ? R.string.action_open_shizuku
                    : R.string.action_get_shizuku);
            maybeShowShizukuPrompt();
        } else {
            dismissShizukuPrompt();
            if (state.stage() == BridgeStage.ACTIVE) {
                shizukuPromptShown = false;
            }
        }
        grantBleButton.setVisibility(state.blePermissionGranted() ? View.GONE : View.VISIBLE);

        boolean combined = state.mode() == BridgeMode.COMBINED;
        styleModeCard(combinedCard, combinedModeButton, combined);
        styleModeCard(dualCard, dualModeButton, !combined);

        renderingUi = true;
        swapABSwitch.setChecked(state.swapAB());
        swapXYSwitch.setChecked(state.swapXY());
        dualLeftABSwitch.setChecked(state.dualLeftSwapAB());
        dualLeftXYSwitch.setChecked(state.dualLeftSwapXY());
        dualRightABSwitch.setChecked(state.dualRightSwapAB());
        dualRightXYSwitch.setChecked(state.dualRightSwapXY());
        testerModeToggle.check(combined ? R.id.tester_btn_combined : R.id.tester_btn_dual);
        int dz = state.stickDeadzonePercent();
        deadzoneToggle.check(deadzoneButtonId(dz));
        deadzoneBadge.setText(dz == 0
                ? getString(R.string.deadzone_badge_zero)
                : getString(R.string.deadzone_badge_format, dz));
        int deepMin = state.screenOffDeepSleepMinutes();
        deepSleepToggle.check(deepSleepButtonId(deepMin));
        deepSleepBadge.setText(deepMin < 0
                ? getString(R.string.deep_sleep_badge_now)
                : (deepMin == 0
                        ? getString(R.string.deep_sleep_badge_never)
                        : getString(R.string.deep_sleep_badge_min, deepMin)));
        wakeScreenSwitch.setChecked(state.wakeScreenOnController());
        wakeBeaconSwitch.setChecked(state.wakeControllerBeacon());
        renderingUi = false;
        refreshEnvironmentHealth();

        String uid = state.shizukuUid() < 0 ? "—" : Integer.toString(state.shizukuUid());
        diagMeta.setText(getString(
                R.string.diagnostics_meta_format,
                uid,
                getString(state.classicGrabbed() ? R.string.grab_active : R.string.grab_idle),
                state.virtualReports()
        ));
        diagLogs.setText(state.logLines().isEmpty()
                ? getString(R.string.no_logs)
                : String.join("\n", state.logLines()));

        testerLiveMetrics.setText(getString(
                R.string.tester_live_metrics_format,
                state.leftStatus(),
                state.rightStatus()
        ));
    }

    @Override
    public void onServiceExited() {
        runOnUiThread(this::finish);
    }

    private void bindViews() {
        bridgeTab = findViewById(R.id.bridge_tab);
        testerTab = findViewById(R.id.tester_tab);
        bottomNav = findViewById(R.id.bottom_nav);
        testerWebView = findViewById(R.id.tester_webview);
        testerLiveMetrics = findViewById(R.id.tester_live_metrics);
        testerModeToggle = findViewById(R.id.tester_mode_toggle);

        heroStageTitle = findViewById(R.id.hero_stage_title);
        heroDetail = findViewById(R.id.hero_detail);
        leftDot = findViewById(R.id.left_dot);
        rightDot = findViewById(R.id.right_dot);
        leftMetrics = findViewById(R.id.left_metrics);
        rightMetrics = findViewById(R.id.right_metrics);
        rescanButton = findViewById(R.id.btn_rescan);
        vibrateButton = findViewById(R.id.btn_vibrate);
        openShizukuButton = findViewById(R.id.btn_open_shizuku);
        grantBleButton = findViewById(R.id.btn_grant_ble);

        combinedCard = findViewById(R.id.card_mode_combined);
        dualCard = findViewById(R.id.card_mode_dual);
        combinedModeButton = findViewById(R.id.btn_mode_combined);
        dualModeButton = findViewById(R.id.btn_mode_dual);

        swapABSwitch = findViewById(R.id.switch_swap_ab);
        swapXYSwitch = findViewById(R.id.switch_swap_xy);
        dualLeftABSwitch = findViewById(R.id.switch_dual_l_ab);
        dualLeftXYSwitch = findViewById(R.id.switch_dual_l_xy);
        dualRightABSwitch = findViewById(R.id.switch_dual_r_ab);
        dualRightXYSwitch = findViewById(R.id.switch_dual_r_xy);

        deadzoneBadge = findViewById(R.id.deadzone_badge);
        deadzoneToggle = findViewById(R.id.deadzone_toggle);
        envBatteryStatus = findViewById(R.id.env_battery_status);
        envBatteryButton = findViewById(R.id.btn_env_battery);
        envBleScanStatus = findViewById(R.id.env_ble_scan_status);
        envBleScanButton = findViewById(R.id.btn_env_ble_scan);
        openWifiButton = findViewById(R.id.btn_open_wifi);
        openBluetoothButton = findViewById(R.id.btn_open_bluetooth);

        deepSleepBadge = findViewById(R.id.deep_sleep_badge);
        deepSleepToggle = findViewById(R.id.deep_sleep_toggle);
        wakeScreenSwitch = findViewById(R.id.switch_wake_screen);
        wakeBeaconSwitch = findViewById(R.id.switch_wake_beacon);
        wakeBeaconNowButton = findViewById(R.id.btn_wake_beacon_now);

        diagMeta = findViewById(R.id.diag_meta);
        diagLogs = findViewById(R.id.diag_logs);
    }

    private void configureToolbar() {
        MaterialToolbar toolbar = findViewById(R.id.top_app_bar);
        MenuItem langItem = toolbar.getMenu()
                .add(0, MENU_LANGUAGE_ID, 0, R.string.action_language)
                .setIcon(R.drawable.ic_language);
        langItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        MenuItem exitItem = toolbar.getMenu()
                .add(0, MENU_EXIT_ID, 1, R.string.action_exit)
                .setIcon(R.drawable.ic_exit);
        exitItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        toolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == MENU_LANGUAGE_ID) {
                showLanguageDialog();
                return true;
            }
            if (bridgeService != null) {
                bridgeService.exitBridge();
            } else {
                finish();
            }
            return true;
        });
    }

    private boolean isShizukuInstalled() {
        return getPackageManager().getLaunchIntentForPackage(SHIZUKU_PACKAGE) != null;
    }

    private void maybeShowShizukuPrompt() {
        if (!visible || isFinishing() || isDestroyed() || shizukuPromptShown) {
            return;
        }
        if (shizukuDialog != null && shizukuDialog.isShowing()) {
            return;
        }
        shizukuPromptShown = true;
        boolean installed = isShizukuInstalled();
        shizukuDialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.shizuku_dialog_title)
                .setMessage(installed
                        ? R.string.shizuku_dialog_message
                        : R.string.shizuku_dialog_message_not_installed)
                .setPositiveButton(
                        installed ? R.string.action_open_shizuku : R.string.action_get_shizuku,
                        (dialog, which) -> openShizukuApp()
                )
                .setNegativeButton(R.string.action_later, null)
                .show();
    }

    private void dismissShizukuPrompt() {
        if (shizukuDialog != null) {
            if (shizukuDialog.isShowing()) {
                shizukuDialog.dismiss();
            }
            shizukuDialog = null;
        }
    }

    private void openShizukuApp() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(SHIZUKU_PACKAGE);
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startActivity(launch);
                return;
            } catch (RuntimeException ignored) {
            }
        }
        try {
            Intent download = new Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(download);
        } catch (RuntimeException ignored) {
            Toast.makeText(this, R.string.toast_shizuku_open_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void showLanguageDialog() {
        String[] labels = new String[]{
                getString(R.string.lang_system),
                getString(R.string.lang_en),
                getString(R.string.lang_zh_cn)
        };
        LocaleListCompat current = AppCompatDelegate.getApplicationLocales();
        int checked = 0;
        if (!current.isEmpty() && current.get(0) != null) {
            checked = "zh".equalsIgnoreCase(current.get(0).getLanguage()) ? 2 : 1;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.lang_dialog_title)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    LocaleListCompat target = switch (which) {
                        case 1 -> LocaleListCompat.forLanguageTags("en");
                        case 2 -> LocaleListCompat.forLanguageTags("zh-CN");
                        default -> LocaleListCompat.getEmptyLocaleList();
                    };
                    dialog.dismiss();
                    AppCompatDelegate.setApplicationLocales(target);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void configureControls() {
        rescanButton.setOnClickListener(v -> {
            if (bridgeService != null) {
                bridgeService.retryAll();
            }
        });
        vibrateButton.setOnClickListener(v -> {
            if (bridgeService == null) {
                Toast.makeText(this, R.string.toast_service_connecting, Toast.LENGTH_SHORT).show();
                return;
            }
            boolean ok = bridgeService.testRumble();
            Toast.makeText(
                    this,
                    ok ? R.string.toast_vibrate_sent : R.string.toast_vibrate_unavailable,
                    Toast.LENGTH_SHORT
            ).show();
        });
        openShizukuButton.setOnClickListener(v -> openShizukuApp());
        grantBleButton.setOnClickListener(v -> requestMissingRuntimePermissions());

        combinedModeButton.setOnClickListener(v -> switchMode(BridgeMode.COMBINED));
        dualModeButton.setOnClickListener(v -> switchMode(BridgeMode.DUAL));

        testerModeToggle.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (renderingUi || !isChecked) {
                return;
            }
            if (checkedId == R.id.tester_btn_combined) {
                switchMode(BridgeMode.COMBINED);
            } else if (checkedId == R.id.tester_btn_dual) {
                switchMode(BridgeMode.DUAL);
            }
        });

        setupAccordion(
                findViewById(R.id.combined_swaps_header),
                findViewById(R.id.combined_swaps_body),
                findViewById(R.id.combined_swaps_arrow)
        );
        setupAccordion(
                findViewById(R.id.dual_swaps_header),
                findViewById(R.id.dual_swaps_body),
                findViewById(R.id.dual_swaps_arrow)
        );
        setupAccordion(
                findViewById(R.id.diag_header),
                findViewById(R.id.diag_body),
                findViewById(R.id.diag_arrow)
        );

        swapABSwitch.setOnCheckedChangeListener((b, checked) -> pushCombinedSwaps());
        swapXYSwitch.setOnCheckedChangeListener((b, checked) -> pushCombinedSwaps());
        dualLeftABSwitch.setOnCheckedChangeListener((b, checked) -> pushDualSwaps());
        dualLeftXYSwitch.setOnCheckedChangeListener((b, checked) -> pushDualSwaps());
        dualRightABSwitch.setOnCheckedChangeListener((b, checked) -> pushDualSwaps());
        dualRightXYSwitch.setOnCheckedChangeListener((b, checked) -> pushDualSwaps());

        deadzoneToggle.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (renderingUi || !isChecked || bridgeService == null) {
                return;
            }
            int pct = deadzonePercentForId(checkedId);
            bridgeService.setStickDeadzonePercent(pct);
        });
        envBatteryButton.setOnClickListener(v -> requestIgnoreBatteryOptimizations());
        envBleScanButton.setOnClickListener(v -> openSettingsSafe(
                new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        ));
        openWifiButton.setOnClickListener(v -> openSettingsSafe(
                new Intent(Settings.ACTION_WIFI_SETTINGS)
        ));
        openBluetoothButton.setOnClickListener(v -> openSettingsSafe(
                new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        ));

        deepSleepToggle.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (renderingUi || !isChecked) {
                return;
            }
            pushPowerPolicy(deepSleepMinutesForId(checkedId));
        });
        wakeScreenSwitch.setOnCheckedChangeListener((b, checked) -> pushPowerPolicy());
        wakeBeaconSwitch.setOnCheckedChangeListener((b, checked) -> pushPowerPolicy());
        wakeBeaconNowButton.setOnClickListener(v -> {
            if (!JoyCon2BleController.hasAdvertisePermission(this)) {
                requestMissingRuntimePermissions();
                Toast.makeText(this, R.string.toast_advertise_permission_needed, Toast.LENGTH_SHORT)
                        .show();
                return;
            }
            if (bridgeService != null) {
                bridgeService.sendWakeControllerBeacon();
                Toast.makeText(this, R.string.toast_wake_beacon_sent, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void configureBottomNav() {
        bottomNav.setOnItemSelectedListener(item -> {
            if (item.getItemId() == R.id.nav_tester) {
                bridgeTab.setVisibility(View.GONE);
                testerTab.setVisibility(View.VISIBLE);
                if (!testerLoaded && testerWebView != null) {
                    testerLoaded = true;
                    testerWebView.loadUrl(testerUrlWithTheme());
                }
                if (testerWebView != null) {
                    testerWebView.requestFocus();
                }
                return true;
            }
            testerTab.setVisibility(View.GONE);
            bridgeTab.setVisibility(View.VISIBLE);
            return true;
        });
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureTesterWebView() {
        WebSettings settings = testerWebView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);

        testerWebView.setBackgroundColor(MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorSurface,
                Color.BLACK
        ));
        testerWebView.addJavascriptInterface(new TesterJsBridge(), "JoyCon2TesterBridge");
        testerWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                if (consoleMessage != null
                        && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.e("TesterWebView", consoleMessage.message()
                            + " @" + consoleMessage.sourceId() + ":" + consoleMessage.lineNumber());
                }
                return super.onConsoleMessage(consoleMessage);
            }
        });
        testerWebView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view,
                    WebResourceRequest request
            ) {
                if (request == null || request.getUrl() == null) {
                    return null;
                }
                if (!TESTER_HOST.equals(request.getUrl().getHost())) {
                    // Block all external network traffic so the embedded tester is 100% offline.
                    return new WebResourceResponse(
                            "text/plain", "UTF-8", 403, "Forbidden",
                            Collections.emptyMap(), new ByteArrayInputStream(new byte[0])
                    );
                }
                String path = request.getUrl().getPath();
                if (path == null || path.isEmpty() || "/".equals(path)) {
                    path = "/index.html";
                }
                if ("/favicon.ico".equals(path)) {
                    return new WebResourceResponse(
                            "image/x-icon", null, 204, "No Content",
                            Collections.emptyMap(), new ByteArrayInputStream(new byte[0])
                    );
                }
                String assetPath = "tester" + path;
                try {
                    InputStream stream = getAssets().open(assetPath);
                    Map<String, String> headers = Collections.singletonMap(
                            "Access-Control-Allow-Origin", "https://" + TESTER_HOST
                    );
                    return new WebResourceResponse(
                            mimeType(assetPath), "UTF-8", 200, "OK", headers, stream
                    );
                } catch (IOException ignored) {
                    return new WebResourceResponse(
                            "text/plain", "UTF-8", 404, "Not Found",
                            Collections.emptyMap(), new ByteArrayInputStream(new byte[0])
                    );
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                syncWebViewTheme();
                if (testerTab.getVisibility() == View.VISIBLE) {
                    view.requestFocus();
                }
            }
        });
    }

    private boolean isNightMode() {
        return (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private String testerUrlWithTheme() {
        String theme = isNightMode() ? "dark" : "light";
        String lang = AppLocaleHelper.activeLanguageCode(this);
        return TESTER_URL + "?theme=" + theme + "&lang=" + lang;
    }

    private void syncWebViewTheme() {
        if (testerWebView == null || !testerLoaded) {
            return;
        }
        String lang = AppLocaleHelper.activeLanguageCode(this);
        testerWebView.evaluateJavascript(
                "window.setBridgeTheme && window.setBridgeTheme(" + isNightMode() + ");"
                        + "window.setBridgeLocale && window.setBridgeLocale('" + lang + "');",
                null
        );
    }

    private void switchMode(BridgeMode mode) {
        if (bridgeService == null) {
            Toast.makeText(this, R.string.toast_service_connecting, Toast.LENGTH_SHORT).show();
            return;
        }
        bridgeService.setMode(mode);
    }

    private void pushCombinedSwaps() {
        if (renderingUi || bridgeService == null) {
            return;
        }
        bridgeService.setCombinedSwaps(swapABSwitch.isChecked(), swapXYSwitch.isChecked());
    }

    private void pushDualSwaps() {
        if (renderingUi || bridgeService == null) {
            return;
        }
        bridgeService.setDualSwaps(
                dualLeftABSwitch.isChecked(),
                dualLeftXYSwitch.isChecked(),
                dualRightABSwitch.isChecked(),
                dualRightXYSwitch.isChecked()
        );
    }

    private void refreshEnvironmentHealth() {
        PowerManager pm = getSystemService(PowerManager.class);
        boolean ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        envBatteryStatus.setText(ignoring ? R.string.env_battery_ok : R.string.env_battery_warn);
        envBatteryStatus.setTextColor(ContextCompat.getColor(
                this,
                ignoring ? R.color.status_connected : R.color.status_scanning
        ));
        envBatteryButton.setVisibility(ignoring ? View.GONE : View.VISIBLE);

        int bleAlways = -1;
        try {
            bleAlways = Settings.Global.getInt(getContentResolver(), "ble_scan_always_enabled", -1);
        } catch (RuntimeException ignored) {
        }
        if (bleAlways == 0) {
            envBleScanStatus.setText(R.string.env_ble_scan_ok);
            envBleScanStatus.setTextColor(ContextCompat.getColor(this, R.color.status_connected));
            envBleScanButton.setVisibility(View.GONE);
        } else if (bleAlways == 1) {
            envBleScanStatus.setText(R.string.env_ble_scan_warn);
            envBleScanStatus.setTextColor(ContextCompat.getColor(this, R.color.status_scanning));
            envBleScanButton.setVisibility(View.VISIBLE);
        } else {
            envBleScanStatus.setText(R.string.env_ble_scan_unknown);
            envBleScanStatus.setTextColor(MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    Color.GRAY
            ));
            envBleScanButton.setVisibility(View.VISIBLE);
        }
    }

    @SuppressLint("BatteryLife")
    private void requestIgnoreBatteryOptimizations() {
        Intent direct = new Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + getPackageName())
        );
        try {
            startActivity(direct);
        } catch (RuntimeException ignored) {
            openSettingsSafe(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private void openSettingsSafe(Intent intent) {
        try {
            startActivity(intent);
        } catch (RuntimeException ignored) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (RuntimeException ignoredAgain) {
            }
        }
    }

    private static int deadzoneButtonId(int percent) {
        if (percent <= 0) return R.id.btn_dz_0;
        if (percent == 1) return R.id.btn_dz_1;
        if (percent <= 2) return R.id.btn_dz_2;
        if (percent <= 4) return R.id.btn_dz_4;
        return R.id.btn_dz_6;
    }

    private static int deadzonePercentForId(int id) {
        if (id == R.id.btn_dz_0) return 0;
        if (id == R.id.btn_dz_1) return 1;
        if (id == R.id.btn_dz_2) return 2;
        if (id == R.id.btn_dz_4) return 4;
        return 6;
    }

    private void pushPowerPolicy() {
        pushPowerPolicy(deepSleepMinutesForId(deepSleepToggle.getCheckedButtonId()));
    }

    private void pushPowerPolicy(int deepSleepMin) {
        if (renderingUi || bridgeService == null) {
            return;
        }
        bridgeService.setPowerPolicy(
                deepSleepMin,
                wakeScreenSwitch.isChecked(),
                wakeBeaconSwitch.isChecked()
        );
    }

    private static int deepSleepButtonId(int minutes) {
        if (minutes < 0) return R.id.btn_sleep_now;
        if (minutes == 0) return R.id.btn_sleep_never;
        if (minutes <= 3) return R.id.btn_sleep_3m;
        if (minutes <= 5) return R.id.btn_sleep_5m;
        return R.id.btn_sleep_10m;
    }

    private static int deepSleepMinutesForId(int id) {
        if (id == R.id.btn_sleep_now) return JoyCon2BleController.DEEP_SLEEP_IMMEDIATE;
        if (id == R.id.btn_sleep_never) return JoyCon2BleController.DEEP_SLEEP_NEVER;
        if (id == R.id.btn_sleep_3m) return 3;
        if (id == R.id.btn_sleep_5m) return 5;
        return 10;
    }

    private void setupAccordion(View header, View body, ImageView arrow) {
        header.setOnClickListener(v -> {
            boolean expand = body.getVisibility() != View.VISIBLE;
            body.setVisibility(expand ? View.VISIBLE : View.GONE);
            arrow.animate().rotation(expand ? 180f : 0f).setDuration(150L).start();
        });
    }

    private void styleModeCard(MaterialCardView card, MaterialButton button, boolean selected) {
        int strokeColor = MaterialColors.getColor(
                this,
                selected
                        ? androidx.appcompat.R.attr.colorPrimary
                        : com.google.android.material.R.attr.colorOutlineVariant,
                Color.GRAY
        );
        int bgColor = MaterialColors.getColor(
                this,
                selected
                        ? com.google.android.material.R.attr.colorPrimaryContainer
                        : com.google.android.material.R.attr.colorSurfaceContainerLow,
                Color.DKGRAY
        );
        card.setStrokeWidth(selected ? dp(2) : dp(1));
        card.setStrokeColor(strokeColor);
        card.setCardBackgroundColor(bgColor);
        button.setText(selected ? R.string.action_active : R.string.action_switch);
        button.setEnabled(!selected);
    }

    private void tintDot(View dot, boolean connected, boolean scanning) {
        int colorRes = connected
                ? R.color.status_connected
                : (scanning ? R.color.status_scanning : R.color.status_offline);
        dot.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, colorRes)));
    }

    private String stageTitle(BridgeStage stage, BridgeMode mode) {
        String modeName = getString(mode == BridgeMode.DUAL
                ? R.string.mode_dual_title
                : R.string.mode_combined_title);
        return switch (stage) {
            case ACTIVE -> getString(R.string.stage_active) + " · " + modeName;
            case SHIZUKU_STOPPED -> getString(R.string.stage_shizuku_stopped);
            case PERMISSION_REQUIRED -> getString(R.string.stage_permission);
            case ERROR -> getString(R.string.stage_error);
            default -> getString(R.string.stage_connecting);
        };
    }

    private int stageColor(BridgeStage stage) {
        return switch (stage) {
            case ACTIVE -> ContextCompat.getColor(this, R.color.status_connected);
            case ERROR -> ContextCompat.getColor(this, R.color.status_error);
            default -> MaterialColors.getColor(
                    this,
                    androidx.appcompat.R.attr.colorPrimary,
                    Color.WHITE
            );
        };
    }

    private void requestMissingRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_ADVERTISE);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQUEST_PERMISSIONS);
        }
    }

    private void applySystemBars() {
        int surfaceColor = MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorSurface,
                Color.BLACK
        );
        boolean light = MaterialColors.isColorLight(surfaceColor);
        getWindow().setStatusBarColor(surfaceColor);
        getWindow().setNavigationBarColor(surfaceColor);
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView())
                .setAppearanceLightStatusBars(light);
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView())
                .setAppearanceLightNavigationBars(light);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static boolean isGamepadEvent(KeyEvent event) {
        int src = event.getSource();
        if ((src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            return true;
        }
        return KeyEvent.isGamepadButton(event.getKeyCode());
    }

    private static String mimeType(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".js")) return "application/javascript";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    /** JavaScript bridge enabling real Switch 2 BLE rumble inside the embedded offline tester. */
    private final class TesterJsBridge {
        @JavascriptInterface
        public void vibrate(int gamepadIndex, int strongMagnitude, int weakMagnitude, int durationMs) {
            JoyCon2BridgeService service = bridgeService;
            if (service != null) {
                service.triggerTesterRumble(gamepadIndex, strongMagnitude, weakMagnitude, durationMs);
            }
        }

        @JavascriptInterface
        public void stopVibrate(int gamepadIndex) {
            JoyCon2BridgeService service = bridgeService;
            if (service != null) {
                service.stopTesterRumble(gamepadIndex);
            }
        }
    }
}
