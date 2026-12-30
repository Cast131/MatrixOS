#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>

@interface MatrixWebView : WKWebView
@end

@implementation MatrixWebView
- (void)willOpenMenu:(NSMenu *)menu withEvent:(NSEvent *)event {
    [menu removeAllItems];
}
@end

@interface MatrixAppDelegate : NSObject <NSApplicationDelegate, WKNavigationDelegate, WKUIDelegate, NSWindowDelegate>
@property (nonatomic, strong) NSWindow *window;
@property (nonatomic, strong) MatrixWebView *webView;
@property (nonatomic, strong) NSTask *pythonTask;
@property (nonatomic, strong) NSPipe *stdoutPipe;
@property (nonatomic, strong) NSMutableString *stdoutBuffer;
@property (nonatomic, assign) BOOL loadedUrl;
@property (nonatomic, assign) BOOL shuttingDown;
@end

@implementation MatrixAppDelegate

- (void)applicationDidFinishLaunching:(NSNotification *)notification {
    [self setupApplicationMenu];
    self.stdoutBuffer = [NSMutableString string];
    self.loadedUrl = NO;
    self.shuttingDown = NO;

    NSString *pythonPath = [self findWorkingPython3];
    if (!pythonPath) {
        [self showMissingPythonAlert];
        [NSApp terminate:nil];
        return;
    }

    [self createMainWindow];
    [self launchPythonBackend:pythonPath];
}

- (BOOL)applicationShouldTerminateAfterLastWindowClosed:(NSApplication *)sender {
    return YES;
}

- (void)applicationWillTerminate:(NSNotification *)notification {
    self.shuttingDown = YES;
    if (self.stdoutPipe) {
        self.stdoutPipe.fileHandleForReading.readabilityHandler = nil;
    }
    if (self.pythonTask && self.pythonTask.isRunning) {
        [self.pythonTask terminate];
        NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:1.2];
        while (self.pythonTask.isRunning && [[NSDate date] compare:deadline] == NSOrderedAscending) {
            [NSThread sleepForTimeInterval:0.05];
        }
        if (self.pythonTask.isRunning) {
            kill(self.pythonTask.processIdentifier, SIGKILL);
        }
    }
}

- (void)setupApplicationMenu {
    NSMenu *menubar = [[NSMenu alloc] init];
    NSMenuItem *appMenuItem = [[NSMenuItem alloc] init];
    [menubar addItem:appMenuItem];

    NSMenu *appMenu = [[NSMenu alloc] init];
    NSMenuItem *quitItem = [[NSMenuItem alloc] initWithTitle:@"Salir de MatrixOS Instalador"
                                                      action:@selector(terminate:)
                                               keyEquivalent:@"q"];
    [appMenu addItem:quitItem];
    [appMenuItem setSubmenu:appMenu];

    NSMenuItem *editMenuItem = [[NSMenuItem alloc] init];
    [menubar addItem:editMenuItem];
    NSMenu *editMenu = [[NSMenu alloc] initWithTitle:@"Edición"];
    [editMenu addItemWithTitle:@"Copiar" action:@selector(copy:) keyEquivalent:@"c"];
    [editMenu addItemWithTitle:@"Seleccionar todo" action:@selector(selectAll:) keyEquivalent:@"a"];
    [editMenuItem setSubmenu:editMenu];

    [NSApp setMainMenu:menubar];
}

- (void)createMainWindow {
    NSRect frame = NSMakeRect(0, 0, 940, 640);
    NSWindowStyleMask style = NSWindowStyleMaskTitled |
                              NSWindowStyleMaskClosable |
                              NSWindowStyleMaskMiniaturizable |
                              NSWindowStyleMaskResizable;

    self.window = [[NSWindow alloc] initWithContentRect:frame
                                              styleMask:style
                                                backing:NSBackingStoreBuffered
                                                  defer:NO];
    self.window.title = @"MatrixOS Instalador";
    self.window.minSize = NSMakeSize(880, 600);
    self.window.appearance = [NSAppearance appearanceNamed:NSAppearanceNameDarkAqua];
    self.window.backgroundColor = [NSColor colorWithRed:0.051 green:0.051 blue:0.059 alpha:1.0];
    self.window.delegate = self;
    [self.window center];

    WKWebViewConfiguration *config = [[WKWebViewConfiguration alloc] init];
    self.webView = [[MatrixWebView alloc] initWithFrame:self.window.contentView.bounds
                                          configuration:config];
    self.webView.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
    self.webView.navigationDelegate = self;
    self.webView.UIDelegate = self;
    [self.webView setValue:@NO forKey:@"drawsBackground"];

    [self.window.contentView addSubview:self.webView];

    NSString *loadingHTML = @"<!DOCTYPE html><html><body style='margin:0;background:#0d0d0f;color:#a1a1aa;font-family:-apple-system,sans-serif;display:flex;height:100vh;align-items:center;justify-content:center;font-size:14px;'>Iniciando diagnóstico del sistema...</body></html>";
    [self.webView loadHTMLString:loadingHTML baseURL:nil];

    [self.window makeKeyAndOrderFront:nil];
    [NSApp activateIgnoringOtherApps:YES];
}

- (BOOL)checkCommandReturnsZero:(NSString *)executable args:(NSArray<NSString *> *)args {
    @try {
        NSTask *task = [[NSTask alloc] init];
        task.executableURL = [NSURL fileURLWithPath:executable];
        task.arguments = args;
        task.standardOutput = [NSFileHandle fileHandleWithNullDevice];
        task.standardError = [NSFileHandle fileHandleWithNullDevice];
        task.standardInput = [NSFileHandle fileHandleWithNullDevice];
        NSError *err = nil;
        if (![task launchAndReturnError:&err]) {
            return NO;
        }
        [task waitUntilExit];
        return task.terminationStatus == 0;
    } @catch (NSException *ex) {
        (void)ex;
        return NO;
    }
}

- (BOOL)isUsablePython3:(NSString *)candidate {
    if (!candidate.length) return NO;
    NSFileManager *fm = [NSFileManager defaultManager];
    if (![fm isExecutableFileAtPath:candidate]) return NO;

    if ([candidate isEqualToString:@"/usr/bin/python3"]) {
        if (![self checkCommandReturnsZero:@"/usr/bin/xcode-select" args:@[@"-p"]]) {
            return NO;
        }
    }

    return [self checkCommandReturnsZero:candidate args:@[@"-c", @"import sys, http.server, zipfile; assert sys.version_info[0] >= 3"]];
}

- (NSString *)findWorkingPython3 {
    NSMutableArray<NSString *> *candidates = [NSMutableArray arrayWithObjects:
        @"/opt/homebrew/bin/python3",
        @"/usr/local/bin/python3",
        @"/Library/Frameworks/Python.framework/Versions/Current/bin/python3",
        nil];

    NSString *envPath = NSProcessInfo.processInfo.environment[@"PATH"];
    if (envPath.length) {
        for (NSString *dir in [envPath componentsSeparatedByString:@":"]) {
            if (dir.length) {
                [candidates addObject:[dir stringByAppendingPathComponent:@"python3"]];
            }
        }
    }
    [candidates addObject:@"/usr/bin/python3"];

    NSMutableSet<NSString *> *seen = [NSMutableSet set];
    for (NSString *cand in candidates) {
        if ([seen containsObject:cand]) continue;
        [seen addObject:cand];
        if ([self isUsablePython3:cand]) {
            return cand;
        }
    }
    return nil;
}

- (void)showMissingPythonAlert {
    NSAlert *alert = [[NSAlert alloc] init];
    alert.alertStyle = NSAlertStyleInformational;
    alert.messageText = @"Se requiere Python 3 para continuar";
    alert.informativeText = @"Tu Mac aún no tiene Python 3 configurado. Puedes descargarlo gratis desde el sitio oficial de Python y volver a abrir MatrixOS Instalador.";
    [alert addButtonWithTitle:@"Descargar Python 3"];
    [alert addButtonWithTitle:@"Cerrar"];
    NSModalResponse resp = [alert runModal];
    if (resp == NSAlertFirstButtonReturn) {
        [[NSWorkspace sharedWorkspace] openURL:[NSURL URLWithString:@"https://www.python.org/downloads/macos/"]];
    }
}

- (void)launchPythonBackend:(NSString *)pythonPath {
    NSString *resourcesPath = [[NSBundle mainBundle] resourcePath];
    NSString *pyzPath = [resourcesPath stringByAppendingPathComponent:@"MatrixOS_Instalador.pyz"];

    if (![[NSFileManager defaultManager] fileExistsAtPath:pyzPath]) {
        [self showBackendError:@"No se encontró el paquete interno MatrixOS_Instalador.pyz dentro de la aplicación."];
        return;
    }

    NSTask *task = [[NSTask alloc] init];
    task.executableURL = [NSURL fileURLWithPath:pythonPath];
    task.arguments = @[pyzPath, @"--windowed", @"--no-browser"];

    NSMutableDictionary *env = [NSMutableDictionary dictionaryWithDictionary:NSProcessInfo.processInfo.environment];
    NSString *currentPath = env[@"PATH"] ?: @"/usr/bin:/bin:/usr/sbin:/sbin";
    env[@"PATH"] = [NSString stringWithFormat:@"/opt/homebrew/bin:/usr/local/bin:%@", currentPath];
    env[@"PYTHONUNBUFFERED"] = @"1";
    task.environment = env;

    self.stdoutPipe = [NSPipe pipe];
    task.standardOutput = self.stdoutPipe;
    task.standardError = [NSPipe pipe];
    task.standardInput = [NSFileHandle fileHandleWithNullDevice];

    __weak typeof(self) weakSelf = self;
    self.stdoutPipe.fileHandleForReading.readabilityHandler = ^(NSFileHandle *handle) {
        NSData *data = handle.availableData;
        if (data.length == 0) {
            handle.readabilityHandler = nil;
            return;
        }
        NSString *chunk = [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
        if (!chunk) return;
        dispatch_async(dispatch_get_main_queue(), ^{
            __strong typeof(weakSelf) strongSelf = weakSelf;
            if (!strongSelf || strongSelf.loadedUrl) return;
            [strongSelf.stdoutBuffer appendString:chunk];
            NSArray<NSString *> *lines = [strongSelf.stdoutBuffer componentsSeparatedByCharactersInSet:[NSCharacterSet newlineCharacterSet]];
            for (NSString *line in lines) {
                if ([line hasPrefix:@"READY "]) {
                    NSString *urlString = [[line substringFromIndex:6] stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
                    NSURL *url = [NSURL URLWithString:urlString];
                    if (url) {
                        strongSelf.loadedUrl = YES;
                        strongSelf.stdoutPipe.fileHandleForReading.readabilityHandler = nil;
                        [strongSelf.webView loadRequest:[NSURLRequest requestWithURL:url]];
                    }
                    break;
                }
            }
        });
    };

    task.terminationHandler = ^(NSTask *finishedTask) {
        dispatch_async(dispatch_get_main_queue(), ^{
            __strong typeof(weakSelf) strongSelf = weakSelf;
            if (!strongSelf || strongSelf.shuttingDown) return;
            if (!strongSelf.loadedUrl && finishedTask.terminationStatus != 0) {
                [strongSelf showBackendError:@"El motor interno del instalador se cerró inesperadamente."];
            } else {
                [NSApp terminate:nil];
            }
        });
    };

    self.pythonTask = task;
    NSError *err = nil;
    if (![task launchAndReturnError:&err]) {
        [self showBackendError:err.localizedDescription ?: @"No se pudo iniciar el proceso auxiliar."];
    }
}

- (void)showBackendError:(NSString *)message {
    NSAlert *alert = [[NSAlert alloc] init];
    alert.alertStyle = NSAlertStyleCritical;
    alert.messageText = @"No se pudo abrir MatrixOS Instalador";
    alert.informativeText = message;
    [alert addButtonWithTitle:@"Cerrar"];
    [alert runModal];
    [NSApp terminate:nil];
}

#pragma mark - WKNavigationDelegate

- (void)webView:(WKWebView *)webView
decidePolicyForNavigationAction:(WKNavigationAction *)navigationAction
decisionHandler:(void (^)(WKNavigationActionPolicy))decisionHandler {
    NSURL *url = navigationAction.request.URL;
    if (!url) {
        decisionHandler(WKNavigationActionPolicyAllow);
        return;
    }

    NSString *scheme = url.scheme.lowercaseString;
    NSString *host = url.host.lowercaseString;

    if ([scheme isEqualToString:@"about"] ||
        (([scheme isEqualToString:@"http"] || [scheme isEqualToString:@"https"]) &&
         ([host isEqualToString:@"127.0.0.1"] || [host isEqualToString:@"localhost"]))) {
        decisionHandler(WKNavigationActionPolicyAllow);
        return;
    }

    if ([scheme isEqualToString:@"http"] || [scheme isEqualToString:@"https"] || [scheme isEqualToString:@"ms-settings"]) {
        [[NSWorkspace sharedWorkspace] openURL:url];
        decisionHandler(WKNavigationActionPolicyCancel);
        return;
    }

    decisionHandler(WKNavigationActionPolicyAllow);
}

- (WKWebView *)webView:(WKWebView *)webView
createWebViewWithConfiguration:(WKWebViewConfiguration *)configuration
   forNavigationAction:(WKNavigationAction *)navigationAction
        windowFeatures:(WKWindowFeatures *)windowFeatures {
    NSURL *url = navigationAction.request.URL;
    if (url) {
        [[NSWorkspace sharedWorkspace] openURL:url];
    }
    return nil;
}

@end

int main(int argc, const char * argv[]) {
    (void)argc;
    (void)argv;
    @autoreleasepool {
        NSApplication *app = [NSApplication sharedApplication];
        [app setActivationPolicy:NSApplicationActivationPolicyRegular];
        MatrixAppDelegate *delegate = [[MatrixAppDelegate alloc] init];
        app.delegate = delegate;
        [app run];
    }
    return 0;
}
