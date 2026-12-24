#import "BackgroundMode.h"

static NSString *const TAG = @"BGDEBUG";
static NSString *const JS_NAMESPACE = @"cordova.plugins.backgroundMode";
static NSString *const RESTORE_ID = @"bgModeRestore";

static int ParseHeartRate(NSData *data) {
    if (data.length < 2) return -1;
    const uint8_t *bytes = data.bytes;
    BOOL contactSupported = (bytes[0] & 0x04) != 0;
    BOOL contactDetected = (bytes[0] & 0x02) != 0;
    if (contactSupported && !contactDetected) return -1;
    if (bytes[0] & 0x01) {
        if (data.length < 3) return -1;
        return bytes[1] | (bytes[2] << 8);
    }
    return bytes[1];
}

@interface BackgroundMode ()

@property (nonatomic, assign) BOOL iosBleAutostart;
@property (nonatomic, assign) BOOL isEnabled;
@property (nonatomic, assign) BOOL isActive;
@property (nonatomic, assign) BOOL isBackground;
@property (nonatomic, assign) BOOL bleWanted;
@property (nonatomic, assign) BOOL linkUp;
@property (nonatomic, assign) NSInteger retryAttempt;
@property (nonatomic, assign) NSInteger reconnectToken;
@property (nonatomic, strong) NSMutableDictionary *settings;
@property (nonatomic, strong) CBCentralManager *centralManager;
@property (nonatomic, strong) CBPeripheral *peripheral;
@property (nonatomic, strong) NSUUID *peripheralUUID;
@property (nonatomic, strong) CBUUID *serviceUUID;
@property (nonatomic, strong) CBUUID *charUUID;
@property (nonatomic, copy) NSString *deviceId;
@property (nonatomic, strong) NSMutableArray *queue;
@property (nonatomic, strong) NSMutableArray *pendingEvents;
@property (nonatomic, strong) NSUserDefaults *defaults;
@property (nonatomic, strong) dispatch_queue_t bleQueue;

@end

@implementation BackgroundMode

- (BOOL)readIOSBleAutostart {
    NSDictionary *settings = self.commandDelegate.settings;
    id value = settings[@"backgroundmodeiosbleautostart"];
    if (value == nil) value = settings[@"BackgroundModeIOSBleAutostart"];
    if (value == nil) return YES;
    if ([value isKindOfClass:[NSNumber class]]) return [value boolValue];
    NSString *text = [[[value description] stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]] lowercaseString];
    if ([text isEqualToString:@"false"] || [text isEqualToString:@"no"] || [text isEqualToString:@"0"]) return NO;
    return YES;
}

- (void)pluginInitialize {
    self.iosBleAutostart = [self readIOSBleAutostart];
    self.defaults = [NSUserDefaults standardUserDefaults];
    self.settings = [NSMutableDictionary dictionary];
    self.queue = [NSMutableArray array];
    self.pendingEvents = [NSMutableArray array];
    self.bleQueue = dispatch_queue_create("io.globules.backgroundmode.ble", DISPATCH_QUEUE_SERIAL);
    self.isBackground = [UIApplication sharedApplication].applicationState != UIApplicationStateActive;
    if (!self.iosBleAutostart) {
        NSLog(@"%@ IOS_BLE_AUTOSTART is false. Leaving the iOS Bluetooth connection to another plugin.", TAG);
        return;
    }
    [self loadSession];

    NSDictionary *options = @{
        CBCentralManagerOptionRestoreIdentifierKey: RESTORE_ID,
        CBCentralManagerOptionShowPowerAlertKey: @NO
    };
    self.centralManager = [[CBCentralManager alloc] initWithDelegate:self queue:self.bleQueue options:options];

    NSNotificationCenter *notes = [NSNotificationCenter defaultCenter];
    [notes addObserver:self selector:@selector(onPause) name:UIApplicationDidEnterBackgroundNotification object:nil];
    [notes addObserver:self selector:@selector(onResume) name:UIApplicationWillEnterForegroundNotification object:nil];
    [notes addObserver:self selector:@selector(onResume) name:UIApplicationDidBecomeActiveNotification object:nil];
    [notes addObserver:self selector:@selector(onTerminate) name:UIApplicationWillTerminateNotification object:nil];
    if (!self.isBackground) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [self onResume];
        });
    }
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

#pragma mark - Commands

- (void)enable:(CDVInvokedUrlCommand*)command {
    dispatch_sync(self.bleQueue, ^{
        self.isEnabled = YES;
        [self.defaults setBool:YES forKey:@"bm_enabled"];
    });
    [UIApplication sharedApplication].idleTimerDisabled = YES;
    [self sendOk:command];
}

- (void)disable:(CDVInvokedUrlCommand*)command {
    __block BOOL endedBle = NO;
    dispatch_sync(self.bleQueue, ^{
        endedBle = self.bleWanted || self.linkUp;
        self.isEnabled = NO;
        [self.defaults setBool:NO forKey:@"bm_enabled"];
        [self stopSessionLocked];
    });
    [UIApplication sharedApplication].idleTimerDisabled = NO;
    [self deliverActivate:NO];
    if (endedBle) [self deliverEvent:@"bleStop" data:nil];
    [self sendOk:command];
}

- (void)configure:(CDVInvokedUrlCommand*)command {
    if (command.arguments.count > 0 && [command.arguments[0] isKindOfClass:[NSDictionary class]]) {
        dispatch_sync(self.bleQueue, ^{
            [self.settings addEntriesFromDictionary:command.arguments[0]];
        });
    }
    [self sendOk:command];
}

- (void)getState:(CDVInvokedUrlCommand*)command {
    __block BOOL enabled = NO;
    __block BOOL active = NO;
    dispatch_sync(self.bleQueue, ^{
        enabled = self.isEnabled;
        active = self.isActive || self.bleWanted;
    });
    NSDictionary *state = @{@"enabled": @(enabled), @"active": @(active)};
    CDVPluginResult *result = [CDVPluginResult resultWithStatus:CDVCommandStatus_OK messageAsDictionary:state];
    [self.commandDelegate sendPluginResult:result callbackId:command.callbackId];
}

- (void)start:(CDVInvokedUrlCommand*)command {
    dispatch_sync(self.bleQueue, ^{
        self.isActive = YES;
        [self.defaults setBool:YES forKey:@"bm_active"];
    });
    [self deliverActivate:YES];
    [self sendOk:command];
}

- (void)stop:(CDVInvokedUrlCommand*)command {
    __block BOOL endedBle = NO;
    dispatch_sync(self.bleQueue, ^{
        endedBle = self.bleWanted || self.linkUp;
        [self stopSessionLocked];
    });
    [self deliverActivate:NO];
    if (endedBle) [self deliverEvent:@"bleStop" data:nil];
    [self sendOk:command];
}

- (void)startBle:(CDVInvokedUrlCommand*)command {
    if (!self.iosBleAutostart) {
        [self sendError:@"IOS_BLE_AUTOSTART is false, so this plugin does not open a Bluetooth connection on iOS." command:command];
        return;
    }
    NSString *deviceId = command.arguments.count > 0 ? [command.arguments[0] description] : @"";
    NSString *serviceId = command.arguments.count > 1 ? [command.arguments[1] description] : @"";
    NSString *charId = command.arguments.count > 2 ? [command.arguments[2] description] : @"";
    NSUUID *uuid = [[NSUUID alloc] initWithUUIDString:deviceId];
    CBUUID *service = [self uuidFromString:serviceId];
    CBUUID *characteristic = [self uuidFromString:charId];
    if (uuid == nil) {
        [self sendError:@"On iOS, deviceId must be the peripheral UUID." command:command];
        return;
    }
    if (service == nil || characteristic == nil) {
        [self sendError:@"serviceUUID and charUUID must be Bluetooth UUIDs." command:command];
        return;
    }

    dispatch_sync(self.bleQueue, ^{
        self.deviceId = deviceId;
        self.peripheralUUID = uuid;
        self.serviceUUID = service;
        self.charUUID = characteristic;
        self.bleWanted = YES;
        self.isActive = YES;
        self.retryAttempt = 0;
        [self saveSessionLocked];
        [self connectSavedPeripheral];
    });
    [self deliverActivate:YES];
    [self sendOk:command];
}

- (void)stopBle:(CDVInvokedUrlCommand*)command {
    __block BOOL endedBle = NO;
    dispatch_sync(self.bleQueue, ^{
        endedBle = self.bleWanted || self.linkUp || self.peripheral != nil;
        [self stopSessionLocked];
    });
    [self deliverActivate:NO];
    if (endedBle) [self deliverEvent:@"bleStop" data:nil];
    [self sendOk:command];
}

- (void)onResume {
    dispatch_async(self.bleQueue, ^{
        self.isBackground = NO;
        NSArray *pending = [self.pendingEvents copy];
        [self.pendingEvents removeAllObjects];
        NSArray *queued = [self.queue copy];
        [self clearQueueLocked];
        dispatch_async(dispatch_get_main_queue(), ^{
            for (NSDictionary *item in pending) {
                [self deliverEvent:item[@"event"] data:item[@"data"]];
            }
            if (queued.count > 0) {
                [self deliverEvent:@"bleSync" data:queued];
            }
        });
    });
}

- (void)onPause {
    dispatch_async(self.bleQueue, ^{
        self.isBackground = YES;
    });
}

- (void)onTerminate {
    if (self.bleQueue == nil) return;
    dispatch_sync(self.bleQueue, ^{
        [self stopSessionLocked];
        self.isEnabled = NO;
    });
}

#pragma mark - Session

- (void)stopSessionLocked {
    self.bleWanted = NO;
    self.isActive = NO;
    self.linkUp = NO;
    self.retryAttempt = 0;
    self.reconnectToken += 1;
    [self.defaults setBool:NO forKey:@"bm_active"];
    [self.defaults setBool:NO forKey:@"bm_ble_wanted"];
    [self.defaults removeObjectForKey:@"bm_device_id"];
    [self.defaults removeObjectForKey:@"bm_service_uuid"];
    [self.defaults removeObjectForKey:@"bm_char_uuid"];
    [self clearQueueLocked];
    [self.pendingEvents removeAllObjects];
    if (self.peripheral != nil) {
        [self.centralManager cancelPeripheralConnection:self.peripheral];
        self.peripheral.delegate = nil;
        self.peripheral = nil;
    }
}

- (void)saveSessionLocked {
    [self.defaults setBool:self.bleWanted forKey:@"bm_ble_wanted"];
    [self.defaults setBool:self.isActive forKey:@"bm_active"];
    if (self.deviceId != nil) [self.defaults setObject:self.deviceId forKey:@"bm_device_id"];
    if (self.serviceUUID != nil) [self.defaults setObject:self.serviceUUID.UUIDString forKey:@"bm_service_uuid"];
    if (self.charUUID != nil) [self.defaults setObject:self.charUUID.UUIDString forKey:@"bm_char_uuid"];
}

- (void)loadSession {
    NSArray *savedQueue = [self.defaults arrayForKey:@"bm_queue"];
    if (savedQueue) self.queue = [savedQueue mutableCopy];
    self.isEnabled = [self.defaults boolForKey:@"bm_enabled"];
    self.bleWanted = [self.defaults boolForKey:@"bm_ble_wanted"];
    self.isActive = [self.defaults boolForKey:@"bm_active"] || self.bleWanted;
    self.deviceId = [self.defaults stringForKey:@"bm_device_id"];
    if (self.deviceId.length > 0) {
        self.peripheralUUID = [[NSUUID alloc] initWithUUIDString:self.deviceId];
    }
    self.serviceUUID = [self uuidFromString:[self.defaults stringForKey:@"bm_service_uuid"]];
    self.charUUID = [self uuidFromString:[self.defaults stringForKey:@"bm_char_uuid"]];
}

- (CBUUID *)uuidFromString:(NSString *)value {
    if (value.length == 0) return nil;
    @try {
        return [CBUUID UUIDWithString:value];
    } @catch (NSException *exception) {
        return nil;
    }
}

- (void)connectSavedPeripheral {
    if (!self.bleWanted || self.peripheralUUID == nil || self.serviceUUID == nil) return;
    if (self.centralManager.state != CBManagerStatePoweredOn) return;

    if (self.peripheral == nil) {
        NSArray *found = [self.centralManager retrievePeripheralsWithIdentifiers:@[self.peripheralUUID]];
        if (found.count == 0) {
            NSLog(@"%@ BLE peripheral is not known to iOS yet", TAG);
            [self scheduleReconnect];
            return;
        }
        self.peripheral = found[0];
    }
    self.peripheral.delegate = self;
    if (self.peripheral.state == CBPeripheralStateConnected) {
        [self.peripheral discoverServices:@[self.serviceUUID]];
        return;
    }
    if (self.peripheral.state == CBPeripheralStateConnecting) return;
    [self.centralManager connectPeripheral:self.peripheral options:nil];
    NSLog(@"%@ BLE connecting", TAG);
}

- (void)scheduleReconnect {
    if (!self.bleWanted) return;
    NSInteger token = ++self.reconnectToken;
    NSTimeInterval delay = MIN(30.0, pow(2.0, MIN(self.retryAttempt, 5)));
    self.retryAttempt += 1;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), self.bleQueue, ^{
        if (token != self.reconnectToken || !self.bleWanted) return;
        [self connectSavedPeripheral];
    });
    NSLog(@"%@ BLE reconnect in %.0fs", TAG, delay);
}

#pragma mark - CoreBluetooth

- (void)centralManagerDidUpdateState:(CBCentralManager *)central {
    if (central.state == CBManagerStatePoweredOn && self.bleWanted) {
        [self connectSavedPeripheral];
    } else if (central.state != CBManagerStatePoweredOn && central.state != CBManagerStateUnknown && central.state != CBManagerStateResetting) {
        NSLog(@"%@ BLE unavailable (%ld)", TAG, (long)central.state);
    }
}

- (void)centralManager:(CBCentralManager *)central willRestoreState:(NSDictionary<NSString *,id> *)dict {
    NSArray *peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey];
    if (peripherals.count > 0) {
        self.peripheral = peripherals[0];
        self.peripheral.delegate = self;
        self.bleWanted = YES;
        self.isActive = YES;
    }
    if (self.bleWanted && self.peripheral.state == CBPeripheralStateConnected && self.serviceUUID != nil) {
        [self.peripheral discoverServices:@[self.serviceUUID]];
    }
}

- (void)centralManager:(CBCentralManager *)central didConnectPeripheral:(CBPeripheral *)peripheral {
    NSLog(@"%@ BLE connected, discovering services", TAG);
    if (self.serviceUUID == nil) return;
    [peripheral discoverServices:@[self.serviceUUID]];
}

- (void)centralManager:(CBCentralManager *)central didFailToConnectPeripheral:(CBPeripheral *)peripheral error:(NSError *)error {
    NSLog(@"%@ BLE connect failed", TAG);
    if (self.bleWanted) [self scheduleReconnect];
}

- (void)centralManager:(CBCentralManager *)central didDisconnectPeripheral:(CBPeripheral *)peripheral error:(NSError *)error {
    BOOL wasUp = self.linkUp;
    self.linkUp = NO;
    if (!self.bleWanted) return;
    if (wasUp) [self emitOrQueue:@"bleDisconnected" data:nil];
    [self scheduleReconnect];
}

- (void)peripheral:(CBPeripheral *)peripheral didDiscoverServices:(NSError *)error {
    if (error || self.serviceUUID == nil) {
        if (self.bleWanted) [self scheduleReconnect];
        return;
    }
    CBService *service = nil;
    for (CBService *candidate in peripheral.services) {
        if ([candidate.UUID isEqual:self.serviceUUID]) {
            service = candidate;
            break;
        }
    }
    if (service == nil || self.charUUID == nil) {
        if (self.bleWanted) [self scheduleReconnect];
        return;
    }
    [peripheral discoverCharacteristics:@[self.charUUID] forService:service];
}

- (void)peripheral:(CBPeripheral *)peripheral didDiscoverCharacteristicsForService:(CBService *)service error:(NSError *)error {
    if (error) {
        if (self.bleWanted) [self scheduleReconnect];
        return;
    }
    CBCharacteristic *characteristic = nil;
    for (CBCharacteristic *candidate in service.characteristics) {
        if ([candidate.UUID isEqual:self.charUUID]) {
            characteristic = candidate;
            break;
        }
    }
    if (characteristic == nil) {
        if (self.bleWanted) [self scheduleReconnect];
        return;
    }
    [peripheral setNotifyValue:YES forCharacteristic:characteristic];
}

- (void)peripheral:(CBPeripheral *)peripheral didUpdateNotificationStateForCharacteristic:(CBCharacteristic *)characteristic error:(NSError *)error {
    if (error || !characteristic.isNotifying) {
        if (self.bleWanted) [self scheduleReconnect];
        return;
    }
    self.retryAttempt = 0;
    self.linkUp = YES;
    [self emitOrQueue:@"bleConnected" data:nil];
    NSLog(@"%@ BLE subscribed", TAG);
}

- (void)peripheral:(CBPeripheral *)peripheral didUpdateValueForCharacteristic:(CBCharacteristic *)characteristic error:(NSError *)error {
    if (error) return;
    int bpm = ParseHeartRate(characteristic.value);
    if (bpm < 0) return;
    NSString *value = [NSString stringWithFormat:@"%d", bpm];
    if (self.isBackground) {
        [self queueDataLocked:value];
    } else {
        [self deliverEvent:@"bleValue" data:@{@"value": value}];
    }
}

#pragma mark - Queue and events

- (void)queueDataLocked:(NSString *)value {
    NSDictionary *item = @{
        @"type": @"bpm",
        @"value": value,
        @"ts": @((long long)([[NSDate date] timeIntervalSince1970] * 1000))
    };
    [self.queue addObject:item];
    if (self.queue.count > 200) {
        [self.queue removeObjectsInRange:NSMakeRange(0, self.queue.count - 150)];
    }
    [self.defaults setObject:self.queue forKey:@"bm_queue"];
}

- (void)clearQueueLocked {
    [self.queue removeAllObjects];
    [self.defaults removeObjectForKey:@"bm_queue"];
}

- (void)emitOrQueue:(NSString *)event data:(id)data {
    if (self.isBackground) {
        NSMutableDictionary *item = [NSMutableDictionary dictionary];
        item[@"event"] = event;
        if (data != nil) item[@"data"] = data;
        [self.pendingEvents addObject:item];
        if (self.pendingEvents.count > 40) [self.pendingEvents removeObjectAtIndex:0];
        return;
    }
    [self deliverEvent:event data:data];
}

- (void)deliverActivate:(BOOL)active {
    NSString *js = [NSString stringWithFormat:@"%@._isActive=%@; %@.fireEvent('%@');",
                    JS_NAMESPACE,
                    active ? @"true" : @"false",
                    JS_NAMESPACE,
                    active ? @"activate" : @"deactivate"];
    [self evalJs:js];
}

- (void)deliverEvent:(NSString *)event data:(id)data {
    NSString *name = [self jsonString:event];
    NSString *js;
    if (data == nil) {
        js = [NSString stringWithFormat:@"cordova.fireDocumentEvent(%@);", name];
    } else {
        js = [NSString stringWithFormat:@"cordova.fireDocumentEvent(%@,%@);", name, [self jsonObject:data]];
    }
    [self evalJs:js];
}

- (void)evalJs:(NSString *)js {
    if (js.length == 0) return;
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.commandDelegate evalJs:js];
    });
}

- (NSString *)jsonString:(NSString *)value {
    NSData *data = [NSJSONSerialization dataWithJSONObject:@[value ?: @""] options:0 error:nil];
    if (data.length < 2) return @"\"\"";
    NSString *wrapped = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
    return [wrapped substringWithRange:NSMakeRange(1, wrapped.length - 2)];
}

- (NSString *)jsonObject:(id)object {
    if (object == nil || ![NSJSONSerialization isValidJSONObject:object]) return @"null";
    NSData *data = [NSJSONSerialization dataWithJSONObject:object options:0 error:nil];
    if (data == nil) return @"null";
    return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
}

- (void)sendOk:(CDVInvokedUrlCommand*)command {
    if (command == nil || command.callbackId == nil) return;
    CDVPluginResult *result = [CDVPluginResult resultWithStatus:CDVCommandStatus_OK];
    [self.commandDelegate sendPluginResult:result callbackId:command.callbackId];
}

- (void)sendError:(NSString *)message command:(CDVInvokedUrlCommand*)command {
    if (command == nil || command.callbackId == nil) return;
    CDVPluginResult *result = [CDVPluginResult resultWithStatus:CDVCommandStatus_ERROR messageAsString:message];
    [self.commandDelegate sendPluginResult:result callbackId:command.callbackId];
}

@end
