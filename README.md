# Cordova Background Mode

Keeps a Cordova app connected to a Bluetooth device after the user leaves the app.

Android uses a foreground service of type `connectedDevice` plus a persistent notification. iOS uses the `bluetooth-central` background mode and CoreBluetooth state restoration.

This plugin does not read location and does not add `ACCESS_BACKGROUND_LOCATION`, `ACCESS_FINE_LOCATION`, or `ACCESS_COARSE_LOCATION`. A direct connection to a device you already found is not a location request. If Play Console still flags background location, another plugin (often a BLE scanner or geolocation) merged that permission into the app. Remove it there when the app does not derive a physical location from scans.

## Install

```bash
cordova plugin add https://github.com/globules-io/cordova-plugin-background-mode.git
```

If `cordova-plugin-ble-central` already owns the iOS connection (`BLUETOOTH_RESTORE_STATE`), turn off this plugin's iOS Bluetooth startup. Otherwise it creates a second `CBCentralManager` and the two fight over the monitor. Reinstall the plugin after changing the variable.

```xml
<plugin name="@globules-io/cordova-plugin-background-mode">
    <variable name="IOS_BLE_AUTOSTART" value="false" />
</plugin>
```

The default is `true`. With `false`, call `start()` only on Android and keep using ble-central for connect and notifications on both platforms. Do not call `startBle()`.

Call `start` or `startBle` while the app is in the foreground. Android 12 and later rejects a foreground-service start from the background.

## Heart rate

`deviceId` is not the same on both platforms. Android wants the Bluetooth MAC address (`AA:BB:CC:DD:EE:FF`). iOS wants the peripheral UUID that CoreBluetooth already knows. Standard heart-rate UUIDs are service `180D` and characteristic `2A37`.

```javascript
cordova.plugins.backgroundMode.configure({
    title: 'Workout',
    text: 'Monitoring heart rate',
    icon: 'icon',
    color: 'F14F4D',
    resume: true,
    hidden: true,
    bigText: false,
    silent: false
});

cordova.plugins.backgroundMode.startBle(deviceId, '180D', '2A37', function () {
    // The service accepted the session. Connection arrives as an event.
}, function (error) {
    console.log(error);
});
```

```javascript
document.addEventListener('bleConnected', function () {});
document.addEventListener('bleValue', function (event) {
    console.log(event.value); // beats per minute, as a string
});
document.addEventListener('bleDisconnected', function () {}); // link dropped; the plugin keeps retrying
document.addEventListener('bleSync', function (event) {
    // Queued samples taken while the UI was in the background.
    // Cordova copies array indexes onto the event: event[0], event[1], ...
});
document.addEventListener('bleStop', function () {});

cordova.plugins.backgroundMode.stopBle();
```

`startBle` reports success when the session is accepted, not when the radio connects. A dropped link retries until `stopBle()`, `stop()`, or `disable()`. Readings taken while the UI is backgrounded are queued (up to 200) and delivered on `bleSync` when the app returns.

`silent: true` still shows the Android foreground notification. Android kills a foreground service that does not post one. Silent mode only hides the heart-rate number. `color`, `hidden`, `resume`, and `bigText` apply to that notification.

## Keep running after the app is swiped away

By default, removing the task stops the service and drops the link. Set this in the app `config.xml` when a workout must survive that:

```xml
<preference name="BackgroundModeSticky" value="true" />
```

The user then has to call `stopBle()` to dismiss the notification. Pressing Home does not stop the session either way.

## Android permissions this plugin adds

- `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_CONNECTED_DEVICE`
- `BLUETOOTH` (API 30 and below) and `BLUETOOTH_CONNECT`
- `POST_NOTIFICATIONS`
- `WAKE_LOCK` while a BLE session is active

`start` and `startBle` ask for `BLUETOOTH_CONNECT` on Android 12+ and for notification permission on Android 13+. The service does not start without Bluetooth permission. If notification permission is denied, Android may replace the notification with its own foreground-service notice.

In Play Console, declare a **Connected device** foreground service. Do not declare a location foreground service for this plugin.

`disableBatteryOptimizations()` opens the system battery list. It does not request `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. `openAppStartSettings()` opens the OEM autostart screen when the phone has one.

## Other methods

`enable()` and `disable()` remember that background mode is armed. `start()` shows the notification without opening a BLE connection. `isEnabled()` and `isActive()` report those two states. `isActive()` means the foreground service is up, not merely that the app is paused.

`moveToBackground`, `moveToForeground`, `excludeFromTaskList`, `isScreenOff`, `wakeUp`, and `unlock` are Android-only.
