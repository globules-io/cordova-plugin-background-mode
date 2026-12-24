package io.globules.cordova.plugin;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;

import org.apache.cordova.CallbackContext;
import org.apache.cordova.CordovaInterface;
import org.apache.cordova.CordovaPlugin;
import org.apache.cordova.CordovaWebView;
import org.apache.cordova.PluginResult;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static android.content.pm.PackageManager.MATCH_DEFAULT_ONLY;
import static android.R.string.cancel;
import static android.R.string.ok;
import static android.R.style.Theme_DeviceDefault_Light_Dialog;

public class BackgroundMode extends CordovaPlugin {

    private static final String TAG = "BGDEBUG";
    private static final String JS_NAMESPACE = "cordova.plugins.backgroundMode";
    private static final String ACTION_UPDATE = "io.globules.cordova.plugin.backgroundMode.UPDATE_NOTIFICATION";
    private static final String PLUGIN_PREFS = "BackgroundModePlugin";
    private static final int REQ_PERMISSIONS = 58231;
    private static final String PERMISSION_BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT";
    private static final String PERMISSION_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";
    private static final Object SETTINGS_LOCK = new Object();

    private static JSONObject settings = new JSONObject();

    private boolean isEnabled;
    private boolean isActive;
    private boolean isBackground;
    private boolean bleSession;
    private boolean sticky;
    private BroadcastReceiver bleReceiver;

    private CallbackContext pendingCallback;
    private JSONArray pendingArgs;
    private String pendingAction;

    @Override
    public void initialize(CordovaInterface cordova, CordovaWebView webView) {
        super.initialize(cordova, webView);
        sticky = preferences.getBoolean("BackgroundModeSticky", false);
        isEnabled = pluginPrefs().getBoolean("enabled", false);
        String saved = pluginPrefs().getString("settings", "");
        if (!saved.isEmpty()) {
            try {
                synchronized (SETTINGS_LOCK) {
                    settings = new JSONObject(saved);
                }
            } catch (JSONException ignored) {
            }
        }
        isActive = isOurServiceRunning();
        bleSession = cordova.getContext()
                .getSharedPreferences(ForegroundService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(ForegroundService.PREF_BLE_ACTIVE, false);
        if (isEnabled || isActive) registerReceiver();
    }

    @Override
    public boolean execute(String action, JSONArray args, CallbackContext callback) throws JSONException {
        Log.d(TAG, "JS execute: " + action);
        switch (action) {
            case "enable":
                enable();
                callback.success();
                return true;
            case "disable":
                disable();
                callback.success();
                return true;
            case "configure":
                configure(args.optJSONObject(0));
                callback.success();
                return true;
            case "getState":
                callback.success(currentState());
                return true;
            case "start":
                ensurePermissions(action, args, callback);
                return true;
            case "startBle":
                if (!validBleArgs(args, callback)) return true;
                ensurePermissions(action, args, callback);
                return true;
            case "stop":
            case "stopBle":
                stopService();
                callback.success();
                return true;
            case "webview":
                keepWebViewRunning();
                callback.success();
                return true;
            case "battery":
                openBatterySettings();
                callback.success();
                return true;
            case "appstart":
                openAppStartSettings(args.optBoolean(0, true));
                callback.success();
                return true;
            case "background":
                moveToBackground();
                callback.success();
                return true;
            case "foreground":
                moveToForeground();
                callback.success();
                return true;
            case "tasklist":
                excludeFromRecents();
                callback.success();
                return true;
            case "dimmed":
                reportScreenOff(callback);
                return true;
            case "wakeup":
                wakeUp();
                callback.success();
                return true;
            case "unlock":
                unlock();
                callback.success();
                return true;
            default:
                return false;
        }
    }

    @Override
    public void onRequestPermissionResult(int requestCode, String[] permissions, int[] grantResults) throws JSONException {
        if (requestCode != REQ_PERMISSIONS) return;
        CallbackContext callback = pendingCallback;
        JSONArray args = pendingArgs;
        String action = pendingAction;
        pendingCallback = null;
        pendingArgs = null;
        pendingAction = null;
        if (callback == null) return;
        if (Build.VERSION.SDK_INT >= 31 && !hasPermission(PERMISSION_BLUETOOTH_CONNECT)) {
            callback.error("Bluetooth connect permission is required to keep a device connected in the background.");
            return;
        }
        performStart(action, args, callback);
    }

    @Override
    public void onResume(boolean multitasking) {
        isBackground = false;
        if (isEnabled || isOurServiceRunning()) {
            registerReceiver();
            notifyUi(false);
        }
    }

    @Override
    public void onPause(boolean multitasking) {
        isBackground = true;
        if (isEnabled) keepWebViewRunning();
        notifyUi(true);
    }

    @Override
    public void onDestroy() {
        Activity activity = cordova.getActivity();
        boolean finishing = activity != null && activity.isFinishing();
        if (finishing && !sticky) {
            setEnabledPersisted(false);
            stopService();
        }
        unregisterReceiver();
    }

    private boolean validBleArgs(JSONArray args, CallbackContext callback) {
        String deviceId = args.optString(0, "").trim().toUpperCase(Locale.US);
        String serviceId = args.optString(1, "").trim();
        String charId = args.optString(2, "").trim();
        if (!BluetoothAdapter.checkBluetoothAddress(deviceId)) {
            callback.error("On Android, deviceId must be a MAC address (AA:BB:CC:DD:EE:FF).");
            return false;
        }
        if (serviceId.isEmpty() || charId.isEmpty()
                || ForegroundService.expandUuid(serviceId) == null
                || ForegroundService.expandUuid(charId) == null) {
            callback.error("serviceUUID and charUUID must be 16-bit or 128-bit Bluetooth UUIDs.");
            return false;
        }
        return true;
    }

    private void ensurePermissions(String action, JSONArray args, CallbackContext callback) {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31 && !hasPermission(PERMISSION_BLUETOOTH_CONNECT)) {
            needed.add(PERMISSION_BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(PERMISSION_POST_NOTIFICATIONS)) {
            needed.add(PERMISSION_POST_NOTIFICATIONS);
        }
        if (needed.isEmpty()) {
            performStart(action, args, callback);
            return;
        }
        if (pendingCallback != null) {
            callback.error("A permission request is already in progress.");
            return;
        }
        pendingCallback = callback;
        pendingArgs = args;
        pendingAction = action;
        try {
            cordova.requestPermissions(this, REQ_PERMISSIONS, needed.toArray(new String[0]));
        } catch (Exception e) {
            pendingCallback = null;
            pendingArgs = null;
            pendingAction = null;
            Log.e(TAG, "Permission request failed", e);
            callback.error(e.getMessage() == null ? "Permission request failed" : e.getMessage());
        }
    }

    private void performStart(String action, JSONArray args, CallbackContext callback) {
        try {
            if ("startBle".equals(action)) startBle(args);
            else startService();
            callback.success();
        } catch (RuntimeException e) {
            Log.e(TAG, action + " failed", e);
            callback.error(e.getMessage() == null ? action + " failed" : e.getMessage());
        }
    }

    private boolean hasPermission(String permission) {
        return cordova.getContext().checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void enable() {
        if (isEnabled) return;
        setEnabledPersisted(true);
        registerReceiver();
    }

    private void disable() {
        if (!isEnabled && !isActive && !isOurServiceRunning()) return;
        setEnabledPersisted(false);
        stopService();
    }

    private void setEnabledPersisted(boolean value) {
        isEnabled = value;
        pluginPrefs().edit().putBoolean("enabled", value).apply();
    }

    private void configure(JSONObject incoming) {
        if (incoming == null) return;
        synchronized (SETTINGS_LOCK) {
            JSONArray names = incoming.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    try {
                        String key = names.getString(i);
                        settings.put(key, incoming.get(key));
                    } catch (JSONException e) {
                        Log.e(TAG, "configure failed", e);
                    }
                }
            }
        }
        pluginPrefs().edit().putString("settings", settingsJson()).apply();
        publishSettings();
    }

    private void startService() {
        registerReceiver();
        Intent intent = serviceIntent();
        intent.putExtra("settings", settingsJson());
        intent.putExtra("sticky", sticky);
        intent.putExtra("uiBackground", isBackground);
        startForegroundCompat(intent);
        if (!isActive) fireEvent("activate");
        isActive = true;
    }

    private void startBle(JSONArray args) {
        String deviceId = args.optString(0, "").trim().toUpperCase(Locale.US);
        registerReceiver();
        Intent intent = serviceIntent();
        intent.putExtra("settings", settingsJson());
        intent.putExtra("sticky", sticky);
        intent.putExtra("uiBackground", isBackground);
        intent.putExtra(ForegroundService.BLE_DEVICE_ID, deviceId);
        intent.putExtra(ForegroundService.BLE_SERVICE_UUID, args.optString(1, "").trim());
        intent.putExtra(ForegroundService.BLE_CHAR_UUID, args.optString(2, "").trim());
        bleSession = true;
        startForegroundCompat(intent);
        if (!isActive) fireEvent("activate");
        isActive = true;
    }

    private void stopService() {
        if (!isActive && !isOurServiceRunning()) return;
        boolean ble = bleSession || cordova.getContext()
                .getSharedPreferences(ForegroundService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(ForegroundService.PREF_BLE_ACTIVE, false);
        bleSession = false;
        Context context = cordova.getContext();
        Intent intent = serviceIntent();
        intent.setAction(ForegroundService.ACTION_BLE_STOP);
        try {
            context.startService(intent);
        } catch (IllegalStateException e) {
            context.stopService(serviceIntent());
        }
        if (isActive) fireEvent("deactivate");
        isActive = false;
        if (ble) emitDocumentEvent("bleStop", null);
    }

    private void startForegroundCompat(Intent intent) {
        Context context = cordova.getContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    private Intent serviceIntent() {
        return new Intent(cordova.getContext(), ForegroundService.class);
    }

    private void notifyUi(boolean background) {
        if (!isOurServiceRunning() && !isActive) return;
        Intent intent = serviceIntent();
        intent.setAction(ForegroundService.ACTION_UI_STATE);
        intent.putExtra("uiBackground", background);
        try {
            cordova.getContext().startService(intent);
        } catch (IllegalStateException e) {
            Log.w(TAG, "UI state not delivered", e);
        }
    }

    private void publishSettings() {
        if (!isOurServiceRunning() && !isActive) return;
        Intent update = new Intent(ACTION_UPDATE);
        update.setPackage(cordova.getContext().getPackageName());
        update.putExtra("settings", settingsJson());
        cordova.getContext().sendBroadcast(update);
    }

    private String settingsJson() {
        synchronized (SETTINGS_LOCK) {
            return settings.toString();
        }
    }

    public static JSONObject getSettings() {
        synchronized (SETTINGS_LOCK) {
            try {
                return new JSONObject(settings.toString());
            } catch (JSONException e) {
                return new JSONObject();
            }
        }
    }

    private JSONObject currentState() throws JSONException {
        JSONObject state = new JSONObject();
        state.put("enabled", isEnabled);
        state.put("active", isActive || isOurServiceRunning());
        return state;
    }

    private boolean isOurServiceRunning() {
        ActivityManager manager = (ActivityManager) cordova.getContext().getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return false;
        try {
            for (ActivityManager.RunningServiceInfo info : manager.getRunningServices(Integer.MAX_VALUE)) {
                if (ForegroundService.class.getName().equals(info.service.getClassName())) return true;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Service lookup failed", e);
        }
        return false;
    }

    private SharedPreferences pluginPrefs() {
        return cordova.getContext().getSharedPreferences(PLUGIN_PREFS, Context.MODE_PRIVATE);
    }

    private void registerReceiver() {
        if (bleReceiver != null) return;
        bleReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                try {
                    switch (intent.getAction()) {
                        case ForegroundService.ACTION_BLE_VALUE:
                            JSONObject payload = new JSONObject();
                            payload.put("value", intent.getStringExtra("value"));
                            emitDocumentEvent("bleValue", payload);
                            break;
                        case ForegroundService.ACTION_BLE_SYNC:
                            String raw = intent.getStringExtra("queue");
                            if (raw != null) {
                                JSONArray queue = new JSONArray(raw);
                                evalJs("cordova.fireDocumentEvent('bleSync'," + queue.toString() + ");");
                            }
                            break;
                        case ForegroundService.ACTION_BLE_CONNECTED:
                            emitDocumentEvent("bleConnected", null);
                            break;
                        case ForegroundService.ACTION_BLE_DISCONNECTED:
                            emitDocumentEvent("bleDisconnected", null);
                            break;
                        case ForegroundService.ACTION_BLE_STOP:
                            emitDocumentEvent("bleStop", null);
                            break;
                        default:
                            break;
                    }
                } catch (JSONException e) {
                    Log.e(TAG, "BLE event dropped", e);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(ForegroundService.ACTION_BLE_SYNC);
        filter.addAction(ForegroundService.ACTION_BLE_VALUE);
        filter.addAction(ForegroundService.ACTION_BLE_STOP);
        filter.addAction(ForegroundService.ACTION_BLE_CONNECTED);
        filter.addAction(ForegroundService.ACTION_BLE_DISCONNECTED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cordova.getContext().registerReceiver(bleReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            cordova.getContext().registerReceiver(bleReceiver, filter);
        }
    }

    private void unregisterReceiver() {
        if (bleReceiver == null) return;
        try {
            cordova.getContext().unregisterReceiver(bleReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        bleReceiver = null;
    }

    private void emitDocumentEvent(String name, JSONObject data) {
        StringBuilder js = new StringBuilder();
        js.append("cordova.fireDocumentEvent(").append(JSONObject.quote(name));
        if (data != null) js.append(',').append(data.toString());
        js.append(");");
        evalJs(js.toString());
    }

    private void fireEvent(String event) {
        boolean active = "activate".equals(event);
        String js = JS_NAMESPACE + "._isActive=" + (active ? "true" : "false")
                + ";" + JS_NAMESPACE + ".fireEvent('" + event + "');";
        evalJs(js);
    }

    private void evalJs(String js) {
        if (webView == null || js == null) return;
        Runnable run = () -> {
            if (webView == null || webView.getEngine() == null) return;
            try {
                webView.getEngine().evaluateJavascript(js, null);
            } catch (Exception e) {
                Log.w(TAG, "JS event dropped", e);
            }
        };
        Activity activity = cordova.getActivity();
        if (activity != null) activity.runOnUiThread(run);
        else run.run();
    }

    private void keepWebViewRunning() {
        Activity activity = cordova.getActivity();
        if (activity == null || webView == null || webView.getEngine() == null) return;
        activity.runOnUiThread(() -> {
            try {
                View view = webView.getEngine().getView();
                if (view != null) view.dispatchWindowVisibilityChanged(View.VISIBLE);
            } catch (Exception e) {
                Log.w(TAG, "keepWebViewRunning failed", e);
            }
        });
    }

    private void openBatterySettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        Activity activity = cordova.getActivity();
        if (activity == null) return;
        Intent intent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            activity.startActivity(intent);
        } catch (Exception e) {
            Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            details.setData(Uri.parse("package:" + activity.getPackageName()));
            details.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(details);
        }
    }

    private void openAppStartSettings(boolean showDialog) {
        Activity activity = cordova.getActivity();
        if (activity == null) return;
        PackageManager packages = activity.getPackageManager();
        for (Intent intent : getOemIntents()) {
            if (packages.resolveActivity(intent, MATCH_DEFAULT_ONLY) == null) continue;
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (!showDialog) {
                activity.startActivity(intent);
                return;
            }
            new AlertDialog.Builder(activity, Theme_DeviceDefault_Light_Dialog)
                    .setMessage("Please enable Auto-start / Background running")
                    .setPositiveButton(ok, (dialog, which) -> activity.startActivity(intent))
                    .setNegativeButton(cancel, null)
                    .setCancelable(true)
                    .show();
            return;
        }
    }

    private void moveToBackground() {
        Activity activity = cordova.getActivity();
        if (activity != null) activity.moveTaskToBack(true);
    }

    private void moveToForeground() {
        Activity activity = cordova.getActivity();
        if (activity == null) return;
        Intent intent = new Intent(activity, activity.getClass());
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        activity.startActivity(intent);
    }

    private void excludeFromRecents() {
        Activity activity = cordova.getActivity();
        if (activity == null) return;
        ActivityManager manager = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return;
        for (ActivityManager.AppTask task : manager.getAppTasks()) {
            task.setExcludeFromRecents(true);
        }
    }

    private void reportScreenOff(CallbackContext callback) {
        PowerManager pm = (PowerManager) cordova.getContext().getSystemService(Context.POWER_SERVICE);
        boolean off = pm == null || !pm.isInteractive();
        callback.sendPluginResult(new PluginResult(PluginResult.Status.OK, off));
    }

    @SuppressWarnings("deprecation")
    private void wakeUp() {
        Activity activity = cordova.getActivity();
        if (activity == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setTurnScreenOn(true);
        }
        PowerManager pm = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        PowerManager.WakeLock wakeLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "backgroundmode:wakeup"
        );
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(3000);
    }

    @SuppressWarnings("deprecation")
    private void unlock() {
        Activity activity = cordova.getActivity();
        if (activity == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(true);
            activity.setTurnScreenOn(true);
            KeyguardManager keyguard = (KeyguardManager) activity.getSystemService(Context.KEYGUARD_SERVICE);
            if (keyguard != null) keyguard.requestDismissKeyguard(activity, null);
            return;
        }
        activity.getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        );
    }

    private List<Intent> getOemIntents() {
        return Arrays.asList(
                new Intent().setComponent(new ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                new Intent().setComponent(new ComponentName("com.miui.securitycenter", "com.miui.powerkeeper.ui.PowerUsageModelActivity")),
                new Intent().setComponent(new ComponentName("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity")),
                new Intent().setComponent(new ComponentName("com.samsung.android.sm_cn", "com.samsung.android.sm.ui.ram.AutoRunActivity")),
                new Intent().setComponent(new ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")),
                new Intent().setComponent(new ComponentName("com.coloros.safecenter", "com.coloros.safe.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"))
        );
    }
}
