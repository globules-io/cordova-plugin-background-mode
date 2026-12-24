#import <Cordova/CDVPlugin.h>
#import <CoreBluetooth/CoreBluetooth.h>

@interface BackgroundMode : CDVPlugin <CBCentralManagerDelegate, CBPeripheralDelegate>

- (void)enable:(CDVInvokedUrlCommand*)command;
- (void)disable:(CDVInvokedUrlCommand*)command;
- (void)configure:(CDVInvokedUrlCommand*)command;
- (void)getState:(CDVInvokedUrlCommand*)command;
- (void)start:(CDVInvokedUrlCommand*)command;
- (void)stop:(CDVInvokedUrlCommand*)command;
- (void)startBle:(CDVInvokedUrlCommand*)command;
- (void)stopBle:(CDVInvokedUrlCommand*)command;

@end
