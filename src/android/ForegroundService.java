package io.globules.cordova.plugin;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.Resources;
import android.graphics.Color;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Foreground service that keeps one known BLE device connected.
 * The service type is connectedDevice. It does not request or read location.
 */
public class ForegroundService extends Service {

    private static final String TAG = "BGDEBUG";
    private static final int NOTIF_ID = 98234157;
    private static final String CHANNEL_ID = "backgroundmode_channel_v2";
    private static final String ACTION_UPDATE = "io.globules.cordova.plugin.backgroundMode.UPDATE_NOTIFICATION";
    private static final long NOTIF_MIN_INTERVAL_MS = 5000L;
    private static final UUID CCC_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public static final String PREFS = "ForegroundServicePrefs";
    public static final String PREF_SERVICE_RUNNING = "serviceRunning";
    public static final String PREF_BLE_ACTIVE = "bleActive";
    public static final String PREF_SETTINGS = "notificationSettings";

    public static final String BLE_DEVICE_ID = "ble_device_id";
    public static final String BLE_SERVICE_UUID = "ble_service_uuid";
    public static final String BLE_CHAR_UUID = "ble_char_uuid";
    public static final String ACTION_BLE_SYNC = "io.globules.cordova.plugin.backgroundMode.BLE_SYNC";
    public static final String ACTION_BLE_VALUE = "io.globules.cordova.plugin.backgroundMode.BLE_VALUE";
    public static final String ACTION_BLE_STOP = "io.globules.cordova.plugin.backgroundMode.BLE_STOP";
    public static final String ACTION_BLE_CONNECTED = "io.globules.cordova.plugin.backgroundMode.BLE_CONNECTED";
    public static final String ACTION_BLE_DISCONNECTED = "io.globules.cordova.plugin.backgroundMode.BLE_DISCONNECTED";
    public static final String ACTION_UI_STATE = "io.globules.cordova.plugin.backgroundMode.UI_STATE";

    private PowerManager.WakeLock wakeLock;
    private BroadcastReceiver updateReceiver;
    private BroadcastReceiver bluetoothReceiver;

    private HandlerThread bleThread;
    private Handler bleHandler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable reconnectRunnable = this::connectNow;

    private BluetoothManager bluetoothManager;
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothGatt bleGatt;

    private SharedPreferences queuePrefs;
    private SharedPreferences servicePrefs;

    private JSONObject notificationSettings = new JSONObject();
    private String liveText;
    private long lastNotifAt;

    private String deviceId;
    private String serviceUUID;
    private String charUUID;

    private boolean isSticky;
    private boolean bleWanted;
    private boolean linkUp;
    private boolean uiInBackground = true;
    private boolean stopping;
    private int retryAttempt;
    private int lastStartId;
    private int lastBpm = Integer.MIN_VALUE;
    private long lastBpmAt;

    @Override
    public void onCreate() {
        super.onCreate();
        queuePrefs = getSharedPreferences("BLEQueue", MODE_PRIVATE);
        servicePrefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        loadSettings(servicePrefs.getString(PREF_SETTINGS, null));
        startBleThread();
        createChannel();
        registerUpdateReceiver();
        registerBluetoothReceiver();
        try {
            // Satisfy the foreground-service deadline even when onStartCommand is slow.
            promoteToForeground();
        } catch (RuntimeException e) {
            Log.e(TAG, "startForeground failed", e);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;

        if (intent != null && intent.hasExtra("sticky")) {
            isSticky = intent.getBooleanExtra("sticky", false);
            servicePrefs.edit().putBoolean("isSticky", isSticky).apply();
        } else {
            isSticky = servicePrefs.getBoolean("isSticky", false);
        }

        try {
            promoteToForeground();
        } catch (RuntimeException e) {
            Log.e(TAG, "startForeground failed", e);
            stopping = true;
            clearBlePrefs();
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (intent != null && intent.hasExtra("settings")) {
            loadSettings(intent.getStringExtra("settings"));
            refreshNotification();
        }

        if (intent != null && intent.hasExtra("uiBackground")) {
            applyUiBackground(intent.getBooleanExtra("uiBackground", true));
        }

        if (intent != null && ACTION_BLE_STOP.equals(intent.getAction())) {
            shutdownFromUser(false);
            return START_NOT_STICKY;
        }
        if (stopping && intent != null
                && (ACTION_UI_STATE.equals(intent.getAction()) || ACTION_BLE_SYNC.equals(intent.getAction()))) {
            return START_NOT_STICKY;
        }
        stopping = false;

        if (intent != null && ACTION_UI_STATE.equals(intent.getAction())) {
            return stickyResult();
        }

        if (intent != null && ACTION_BLE_SYNC.equals(intent.getAction())) {
            if (bleHandler != null) bleHandler.post(this::syncQueueToJs);
            return stickyResult();
        }

        if (intent != null && intent.hasExtra(BLE_DEVICE_ID)) {
            beginSession(
                    intent.getStringExtra(BLE_DEVICE_ID),
                    intent.getStringExtra(BLE_SERVICE_UUID),
                    intent.getStringExtra(BLE_CHAR_UUID)
            );
        } else {
            restoreSessionIfNeeded();
        }

        return stickyResult();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!isSticky) {
            Log.d(TAG, "Task removed, stopping session");
            shutdownFromUser(true);
        }
    }

    @Override
    public void onDestroy() {
        stopping = true;
        bleWanted = false;
        unregisterQuietly(updateReceiver);
        unregisterQuietly(bluetoothReceiver);
        updateReceiver = null;
        bluetoothReceiver = null;
        releaseWakeLock();
        if (bleHandler != null) {
            bleHandler.removeCallbacksAndMessages(null);
            bleHandler.post(() -> {
                closeGatt();
                if (bleThread != null) bleThread.quitSafely();
            });
        } else {
            closeGatt();
        }
        servicePrefs.edit().putBoolean(PREF_SERVICE_RUNNING, false).apply();
        removeForegroundNotification();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private int stickyResult() {
        return isSticky ? START_STICKY : START_NOT_STICKY;
    }

    private void promoteToForeground() {
        createChannel();
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIF_ID, notification);
        }
        servicePrefs.edit().putBoolean(PREF_SERVICE_RUNNING, true).apply();
    }

    private void beginSession(String id, String service, String characteristic) {
        if (id != null) id = id.trim().toUpperCase(Locale.US);
        if (id == null || !BluetoothAdapter.checkBluetoothAddress(id)) {
            Log.e(TAG, "Ignoring BLE session, deviceId is not a MAC address");
            return;
        }
        if (service == null || characteristic == null || expandUuid(service) == null || expandUuid(characteristic) == null) {
            Log.e(TAG, "Ignoring BLE session, UUID is invalid");
            return;
        }
        boolean sameLink = id.equals(deviceId)
                && Objects.equals(expandUuid(service), expandUuid(serviceUUID))
                && Objects.equals(expandUuid(characteristic), expandUuid(charUUID))
                && bleGatt != null
                && bleWanted;
        deviceId = id;
        serviceUUID = service;
        charUUID = characteristic;
        bleWanted = true;
        saveBlePrefs();
        keepAwake();
        if (sameLink) return;
        retryAttempt = 0;
        linkUp = false;
        if (bleHandler != null) {
            bleHandler.post(this::connectNow);
        }
    }

    private void restoreSessionIfNeeded() {
        if (!servicePrefs.getBoolean(PREF_BLE_ACTIVE, false)) return;
        if (bleGatt != null && bleWanted) return;
        beginSession(
                servicePrefs.getString(BLE_DEVICE_ID, null),
                servicePrefs.getString(BLE_SERVICE_UUID, null),
                servicePrefs.getString(BLE_CHAR_UUID, null)
        );
    }

    private void saveBlePrefs() {
        servicePrefs.edit()
                .putBoolean(PREF_BLE_ACTIVE, true)
                .putString(BLE_DEVICE_ID, deviceId)
                .putString(BLE_SERVICE_UUID, serviceUUID)
                .putString(BLE_CHAR_UUID, charUUID)
                .apply();
    }

    private void clearBlePrefs() {
        servicePrefs.edit()
                .putBoolean(PREF_BLE_ACTIVE, false)
                .remove(BLE_DEVICE_ID)
                .remove(BLE_SERVICE_UUID)
                .remove(BLE_CHAR_UUID)
                .apply();
    }

    private void shutdownFromUser(boolean unconditional) {
        stopping = true;
        bleWanted = false;
        linkUp = false;
        liveText = null;
        clearBlePrefs();
        clearQueue();
        releaseWakeLock();
        if (bleHandler != null) {
            bleHandler.removeCallbacksAndMessages(null);
            bleHandler.post(this::closeGatt);
        } else {
            closeGatt();
        }
        removeForegroundNotification();
        if (unconditional) stopSelf();
        else stopSelf(lastStartId);
    }

    private void applyUiBackground(boolean background) {
        if (bleHandler == null) {
            uiInBackground = background;
            return;
        }
        bleHandler.post(() -> {
            uiInBackground = background;
            if (!background) syncQueueToJs();
        });
    }

    private void startBleThread() {
        bleThread = new HandlerThread("BLEThread");
        bleThread.start();
        bleHandler = new Handler(bleThread.getLooper());
        bluetoothManager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        bluetoothAdapter = bluetoothManager != null ? bluetoothManager.getAdapter() : null;
    }

    @SuppressLint("MissingPermission")
    private void connectNow() {
        if (bleHandler != null) bleHandler.removeCallbacks(reconnectRunnable);
        if (!bleWanted || deviceId == null) return;
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            scheduleReconnect();
            return;
        }
        if (!BluetoothAdapter.checkBluetoothAddress(deviceId)) {
            bleWanted = false;
            clearBlePrefs();
            return;
        }
        closeGatt();
        try {
            BluetoothDevice device = bluetoothAdapter.getRemoteDevice(deviceId);
            // Callbacks are posted onto bleHandler, so assign bleGatt before those run.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bleGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                bleGatt = device.connectGatt(this, false, gattCallback);
            }
            Log.d(TAG, "BLE connecting");
        } catch (IllegalArgumentException e) {
            Log.e(TAG, "BLE address rejected", e);
            bleWanted = false;
            clearBlePrefs();
        } catch (SecurityException e) {
            Log.e(TAG, "BLUETOOTH_CONNECT not granted", e);
            bleWanted = false;
            clearBlePrefs();
            broadcastDisconnected();
        }
    }

    private void scheduleReconnect() {
        if (!bleWanted || bleHandler == null || stopping) return;
        long delay = Math.min(30_000L, 1000L << Math.min(retryAttempt, 5));
        retryAttempt++;
        bleHandler.removeCallbacks(reconnectRunnable);
        bleHandler.postDelayed(reconnectRunnable, delay);
        keepAwake();
        Log.d(TAG, "BLE reconnect in " + delay + "ms");
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (bleHandler == null) return;
            bleHandler.post(() -> handleConnectionState(gatt, status, newState));
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (bleHandler == null) return;
            bleHandler.post(() -> {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    subscribe(gatt);
                } else if (bleWanted) {
                    closeGatt();
                    scheduleReconnect();
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            if (bleHandler == null) return;
            bleHandler.post(() -> {
                if (gatt != bleGatt) return;
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    linkUp = true;
                    retryAttempt = 0;
                    broadcastConnected();
                    Log.d(TAG, "BLE subscribed");
                } else if (bleWanted) {
                    closeGatt();
                    scheduleReconnect();
                }
            });
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            // API 33+ forwards the byte[] callback to this method, which still reads getValue().
            byte[] value = characteristic == null ? null : characteristic.getValue();
            postHeartRate(value);
        }
    };

    private void postHeartRate(byte[] value) {
        if (bleHandler == null || value == null) return;
        byte[] copy = Arrays.copyOf(value, value.length);
        bleHandler.post(() -> handleHeartRate(copy));
    }

    @SuppressLint("MissingPermission")
    private void handleConnectionState(BluetoothGatt gatt, int status, int newState) {
        // closeGatt() already closed the previous client. Closing it again crashes some stacks.
        if (gatt != bleGatt) return;
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                closeGatt();
                if (bleWanted) scheduleReconnect();
                return;
            }
            bleHandler.postDelayed(() -> {
                if (bleGatt != gatt || !bleWanted) return;
                try {
                    gatt.discoverServices();
                } catch (SecurityException e) {
                    Log.e(TAG, "discoverServices denied", e);
                    bleWanted = false;
                    clearBlePrefs();
                }
            }, 300);
            return;
        }
        if (newState != BluetoothProfile.STATE_DISCONNECTED) return;
        boolean wasUp = linkUp;
        linkUp = false;
        closeGatt();
        if (wasUp) broadcastDisconnected();
        if (bleWanted) scheduleReconnect();
    }

    @SuppressLint({"MissingPermission", "deprecation"})
    private void subscribe(BluetoothGatt gatt) {
        if (bleGatt != gatt || !bleWanted) return;
        UUID serviceId = expandUuid(serviceUUID);
        UUID characteristicId = expandUuid(charUUID);
        if (serviceId == null || characteristicId == null) {
            bleWanted = false;
            clearBlePrefs();
            return;
        }
        BluetoothGattService service = gatt.getService(serviceId);
        BluetoothGattCharacteristic characteristic = service == null ? null : service.getCharacteristic(characteristicId);
        if (characteristic == null) {
            Log.e(TAG, "BLE service or characteristic missing");
            closeGatt();
            scheduleReconnect();
            return;
        }
        try {
            gatt.setCharacteristicNotification(characteristic, true);
            BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCC_UUID);
            if (descriptor == null) {
                linkUp = true;
                retryAttempt = 0;
                broadcastConnected();
                return;
            }
            int properties = characteristic.getProperties();
            byte[] enable = (properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                    && (properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                    ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            descriptor.setValue(enable);
            if (!gatt.writeDescriptor(descriptor)) {
                closeGatt();
                scheduleReconnect();
            }
        } catch (SecurityException e) {
            Log.e(TAG, "BLE subscribe denied", e);
            bleWanted = false;
            clearBlePrefs();
        }
    }

    private void handleHeartRate(byte[] data) {
        int bpm = parseHeartRate(data);
        if (bpm < 0) return;
        long now = SystemClock.elapsedRealtime();
        if (bpm == lastBpm && now - lastBpmAt < 40) return;
        lastBpm = bpm;
        lastBpmAt = now;
        String value = Integer.toString(bpm);
        if (uiInBackground) {
            queueData(value);
        } else {
            sendValueToJs(value);
        }
        mainHandler.post(() -> showHeartRate(bpm));
        keepAwake();
    }

    /**
     * Bluetooth Heart Rate Measurement: flags in byte 0, UINT8 or little-endian UINT16 after that.
     * Returns -1 when the packet is empty or the sensor reports that it is not in contact.
     */
    static int parseHeartRate(byte[] data) {
        if (data == null || data.length < 2) return -1;
        int flags = data[0] & 0xFF;
        boolean contactSupported = (flags & 0x04) != 0;
        boolean contactDetected = (flags & 0x02) != 0;
        if (contactSupported && !contactDetected) return -1;
        if ((flags & 0x01) != 0) {
            if (data.length < 3) return -1;
            return (data[1] & 0xFF) | ((data[2] & 0xFF) << 8);
        }
        return data[1] & 0xFF;
    }

    static UUID expandUuid(String shortUuid) {
        if (shortUuid == null) return null;
        String value = shortUuid.trim();
        if (value.length() == 4) {
            value = "0000" + value + "-0000-1000-8000-00805f9b34fb";
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void queueData(String value) {
        JSONArray queue = getQueue();
        try {
            JSONObject item = new JSONObject();
            item.put("type", "bpm");
            item.put("value", value);
            item.put("ts", System.currentTimeMillis());
            queue.put(item);
            if (queue.length() > 200) {
                while (queue.length() > 150) queue.remove(0);
            }
            queuePrefs.edit().putString("queue", queue.toString()).apply();
        } catch (JSONException e) {
            Log.e(TAG, "Queue write failed", e);
        }
    }

    private JSONArray getQueue() {
        String raw = queuePrefs.getString("queue", "[]");
        try {
            return new JSONArray(raw);
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    private void sendValueToJs(String value) {
        Intent intent = new Intent(ACTION_BLE_VALUE);
        intent.putExtra("value", value);
        intent.setPackage(getPackageName());
        sendBroadcast(intent);
    }

    private void syncQueueToJs() {
        JSONArray queue = getQueue();
        if (queue.length() == 0) return;
        Intent intent = new Intent(ACTION_BLE_SYNC);
        intent.putExtra("queue", queue.toString());
        intent.setPackage(getPackageName());
        sendBroadcast(intent);
        clearQueue();
    }

    private void clearQueue() {
        queuePrefs.edit().remove("queue").apply();
    }

    private void broadcastDisconnected() {
        Intent intent = new Intent(ACTION_BLE_DISCONNECTED);
        intent.setPackage(getPackageName());
        sendBroadcast(intent);
    }

    private void broadcastConnected() {
        Intent intent = new Intent(ACTION_BLE_CONNECTED);
        intent.setPackage(getPackageName());
        sendBroadcast(intent);
    }

    private void closeGatt() {
        BluetoothGatt gatt = bleGatt;
        bleGatt = null;
        if (gatt == null) return;
        try {
            gatt.disconnect();
        } catch (Exception ignored) {
        }
        try {
            gatt.close();
        } catch (Exception ignored) {
        }
    }

    private void registerUpdateReceiver() {
        updateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                loadSettings(intent.getStringExtra("settings"));
                refreshNotification();
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_UPDATE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(updateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(updateReceiver, filter);
        }
    }

    private void registerBluetoothReceiver() {
        bluetoothReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (bleHandler == null) return;
                if (state == BluetoothAdapter.STATE_ON && bleWanted) {
                    retryAttempt = 0;
                    bleHandler.post(ForegroundService.this::connectNow);
                } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                    bleHandler.post(() -> {
                        linkUp = false;
                        closeGatt();
                    });
                }
            }
        };
        IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // System broadcast. NOT_EXPORTED would drop it.
            registerReceiver(bluetoothReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(bluetoothReceiver, filter);
        }
    }

    private void unregisterQuietly(BroadcastReceiver receiver) {
        if (receiver == null) return;
        try {
            unregisterReceiver(receiver);
        } catch (IllegalArgumentException ignored) {
        }
    }

    /**
     * Held only while a BLE session is active, and released in shutdown and onDestroy.
     * acquire(long) stacks independent release runnables, so a timeout cannot be refreshed safely.
     */
    @SuppressLint("WakelockTimeout")
    private void keepAwake() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "backgroundmode:wakelock");
            wakeLock.setReferenceCounted(false);
        }
        if (!wakeLock.isHeld()) {
            wakeLock.acquire();
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void loadSettings(String json) {
        if (json == null || json.isEmpty()) return;
        try {
            notificationSettings = new JSONObject(json);
            servicePrefs.edit().putString(PREF_SETTINGS, json).apply();
        } catch (JSONException e) {
            Log.e(TAG, "Ignoring notification settings", e);
        }
    }

    private void refreshNotification() {
        Notification notification = buildNotification();
        NotificationManager manager = getNotificationManager();
        if (manager != null) manager.notify(NOTIF_ID, notification);
    }

    private void showHeartRate(int bpm) {
        if (notificationSettings.optBoolean("silent", false)) return;
        liveText = "Heart rate " + bpm + " bpm";
        long now = SystemClock.elapsedRealtime();
        if (now - lastNotifAt < NOTIF_MIN_INTERVAL_MS) return;
        lastNotifAt = now;
        refreshNotification();
    }

    private Notification buildNotification() {
        String title = notificationSettings.optString("title", "App is running");
        String text = notificationSettings.optString("text", "Background service active");
        boolean silent = notificationSettings.optBoolean("silent", false);
        if (!silent && liveText != null) text = liveText;

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        builder.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(getIconId(notificationSettings.optString("icon", "icon")))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_LOW)
                .setVisibility(notificationSettings.optBoolean("hidden", true)
                        ? Notification.VISIBILITY_SECRET
                        : Notification.VISIBILITY_PUBLIC);

        if (notificationSettings.optBoolean("bigText", false)) {
            builder.setStyle(new Notification.BigTextStyle().bigText(text));
        }

        String color = notificationSettings.optString("color", "");
        if (!color.isEmpty()) {
            try {
                if (!color.startsWith("#")) color = "#" + color;
                builder.setColor(Color.parseColor(color));
            } catch (IllegalArgumentException ignored) {
            }
        }

        if (notificationSettings.optBoolean("resume", true)) {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch != null) {
                PendingIntent pending = PendingIntent.getActivity(
                        this,
                        0,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                );
                builder.setContentIntent(pending);
            }
        }
        return builder.build();
    }

    private int getIconId(String name) {
        Resources resources = getResources();
        int id = resources.getIdentifier(name, "drawable", getPackageName());
        if (id == 0) id = resources.getIdentifier(name, "mipmap", getPackageName());
        if (id == 0) id = resources.getIdentifier("ic_launcher", "mipmap", getPackageName());
        if (id == 0) id = android.R.drawable.ic_dialog_info;
        return id;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Device connection",
                NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("Shown while a Bluetooth device stays connected.");
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        NotificationManager manager = getNotificationManager();
        if (manager != null) manager.createNotificationChannel(channel);
    }

    private void removeForegroundNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) {
        }
        NotificationManager manager = getNotificationManager();
        if (manager != null) manager.cancel(NOTIF_ID);
    }

    private NotificationManager getNotificationManager() {
        return (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    }
}
