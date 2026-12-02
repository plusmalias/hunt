import AppKit
import CoreLocation
import Foundation
import WebKit

/// Native macOS standalone desktop shell for Hunt Desktop Companion.
/// Launches the bundled Kotlin `:desktop` engine privately on an ephemeral loopback port
/// (no browser tab, no exposed URL bar), renders the tactical UI inside a native dark NSWindow
/// with WKWebView, bridges native Finder open/save panels + macOS CoreLocation, and cleanly flushes overnight captures on Quit.
@MainActor
final class HuntDesktopDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate,
    WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler, WKDownloadDelegate, CLLocationManagerDelegate
{
    private var window: NSWindow!
    private var webView: WKWebView!
    private var engineProcess: Process?
    private var engineReady = false
    private var readyURL: URL?
    private var locationManager: CLLocationManager?
    private var pendingLocationRequest = false

    func applicationDidFinishLaunching(_ notification: Notification) {
        setupMenus()
        setupWindow()
        showLoadingSplash()
        startEmbeddedEngine()
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        true
    }

    func applicationWillTerminate(_ notification: Notification) {
        stopEmbeddedEngine()
    }

    // MARK: - Native Menu Bar (Cmd+Q, Cmd+C/V/X/A, Cmd+R, Window)

    private func setupMenus() {
        let mainMenu = NSMenu()

        let appItem = NSMenuItem()
        let appMenu = NSMenu()
        appMenu.addItem(withTitle: "About Hunt Desktop", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "Hide Hunt Desktop", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "Quit Hunt Desktop", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        appItem.submenu = appMenu
        mainMenu.addItem(appItem)

        let editItem = NSMenuItem()
        let editMenu = NSMenu(title: "Edit")
        editMenu.addItem(withTitle: "Undo", action: Selector(("undo:")), keyEquivalent: "z")
        editMenu.addItem(withTitle: "Redo", action: Selector(("redo:")), keyEquivalent: "Z")
        editMenu.addItem(.separator())
        editMenu.addItem(withTitle: "Cut", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        editMenu.addItem(withTitle: "Copy", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "Paste", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "Select All", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editItem.submenu = editMenu
        mainMenu.addItem(editItem)

        let viewItem = NSMenuItem()
        let viewMenu = NSMenu(title: "View")
        let reloadItem = NSMenuItem(title: "Reload Interface", action: #selector(reloadWebView), keyEquivalent: "r")
        reloadItem.target = self
        viewMenu.addItem(reloadItem)
        viewMenu.addItem(withTitle: "Enter Full Screen", action: #selector(NSWindow.toggleFullScreen(_:)), keyEquivalent: "f")
        viewItem.submenu = viewMenu
        mainMenu.addItem(viewItem)

        let winItem = NSMenuItem()
        let winMenu = NSMenu(title: "Window")
        winMenu.addItem(withTitle: "Minimize", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        winMenu.addItem(withTitle: "Close Window", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        winItem.submenu = winMenu
        mainMenu.addItem(winItem)

        NSApp.mainMenu = mainMenu
    }

    @objc private func reloadWebView() {
        if let url = readyURL {
            webView.load(URLRequest(url: url))
        }
    }

    // MARK: - Native Dark Window & WKWebView

    private func setupWindow() {
        let cfg = WKWebViewConfiguration()
        cfg.userContentController.add(self, name: "huntPickPath")
        cfg.userContentController.add(self, name: "huntLocateMe")
        cfg.userContentController.add(self, name: "huntSaveExport")
        cfg.preferences.setValue(true, forKey: "developerExtrasEnabled")

        let frame = NSRect(x: 0, y: 0, width: 1380, height: 860)
        window = NSWindow(
            contentRect: frame,
            styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered,
            defer: false
        )
        window.title = "Hunt Desktop"
        window.minSize = NSSize(width: 980, height: 640)
        window.appearance = NSAppearance(named: .darkAqua)
        window.backgroundColor = NSColor(red: 0.027, green: 0.047, blue: 0.071, alpha: 1.0)
        window.titlebarAppearsTransparent = false
        window.isReleasedWhenClosed = false
        window.delegate = self
        window.center()

        webView = WKWebView(frame: frame, configuration: cfg)
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.setValue(false, forKey: "drawsBackground")
        webView.autoresizingMask = [.width, .height]
        window.contentView = webView

        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    private func showLoadingSplash(message: String = "Starting Hunt RF Engine…") {
        let safeMsg = message
            .replacingOccurrences(of: "&", with: "&amp;")
            .replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;")
        let html = """
        <!DOCTYPE html><html><head><meta charset="utf-8"><style>
        body{margin:0;height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;
        background:#070C12;color:#E6F0FA;font-family:-apple-system,BlinkMacSystemFont,sans-serif;gap:14px;}
        .ring{width:56px;height:56px;border-radius:50%;border:3px solid #152536;border-top-color:#55E0C3;
        animation:spin 0.9s linear infinite;}
        @keyframes spin{to{transform:rotate(360deg)}}
        .title{font-weight:800;letter-spacing:1.4px;font-size:15px;color:#55E0C3;}
        .sub{font-size:12px;color:#829BB5;max-width:520px;text-align:center;line-height:1.5;}
        </style></head><body>
        <div class="ring"></div>
        <div class="title">HUNT DESKTOP</div>
        <div class="sub">\(safeMsg)</div>
        </body></html>
        """
        webView.loadHTMLString(html, baseURL: nil)
    }

    // MARK: - Embedded Kotlin Engine Lifecycle

    private func locateJavaHome() -> String? {
        let fm = FileManager.default
        if let env = ProcessInfo.processInfo.environment["JAVA_HOME"], !env.isEmpty,
           fm.isExecutableFile(atPath: env + "/bin/java") {
            return env
        }
        let candidates = [
            "/Library/Java/JavaVirtualMachines/amazon-corretto-17.jdk/Contents/Home",
            "/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home",
            "/Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home",
        ]
        for c in candidates where fm.isExecutableFile(atPath: c + "/bin/java") {
            return c
        }
        let task = Process()
        task.executableURL = URL(fileURLWithPath: "/usr/libexec/java_home")
        task.arguments = ["-v", "17+"]
        let pipe = Pipe()
        task.standardOutput = pipe
        task.standardError = Pipe()
        if (try? task.run()) != nil {
            task.waitUntilExit()
            if task.terminationStatus == 0 {
                let s = String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8)?
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                if let s, !s.isEmpty { return s }
            }
        }
        return nil
    }

    private func startEmbeddedEngine() {
        let fm = FileManager.default
        guard let resURL = Bundle.main.resourceURL else {
            showLoadingSplash(message: "Bundle resources missing. Re-run build-macos-app.sh.")
            return
        }
        let appBin = resURL.appendingPathComponent("app/bin/hunt-desktop").path
        guard fm.isExecutableFile(atPath: appBin) else {
            showLoadingSplash(message: "Embedded engine missing at \(appBin)")
            return
        }

        let logDir = URL(fileURLWithPath: NSHomeDirectory()).appendingPathComponent(".hunt-desktop")
        try? fm.createDirectory(at: logDir, withIntermediateDirectories: true)
        let logFile = logDir.appendingPathComponent("desktop.log")
        if !fm.fileExists(atPath: logFile.path) { fm.createFile(atPath: logFile.path, contents: nil) }
        let logHandle = try? FileHandle(forWritingTo: logFile)
        _ = try? logHandle?.seekToEnd()

        var env = ProcessInfo.processInfo.environment
        if let jh = locateJavaHome() {
            env["JAVA_HOME"] = jh
            env["PATH"] = jh + "/bin:" + (env["PATH"] ?? "/usr/bin:/bin:/usr/sbin:/sbin")
        }
        let defaultSdk = NSHomeDirectory() + "/Library/Android/sdk"
        if (env["ANDROID_HOME"] ?? "").isEmpty && fm.fileExists(atPath: defaultSdk) {
            env["ANDROID_HOME"] = defaultSdk
        }

        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: appBin)
        proc.arguments = [
            "--headless",
            "--port", "0",
            "--parent-pid", String(ProcessInfo.processInfo.processIdentifier),
        ]
        proc.environment = env

        let pipe = Pipe()
        proc.standardOutput = pipe
        proc.standardError = pipe
        engineProcess = proc

        pipe.fileHandleForReading.readabilityHandler = { [weak self] handle in
            let data = handle.availableData
            if data.isEmpty { return }
            try? logHandle?.write(contentsOf: data)
            guard let text = String(data: data, encoding: .utf8) else { return }
            for line in text.components(separatedBy: .newlines) {
                if line.hasPrefix("HUNT_DESKTOP_READY ") {
                    let urlStr = line.replacingOccurrences(of: "HUNT_DESKTOP_READY ", with: "")
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    if let url = URL(string: urlStr) {
                        DispatchQueue.main.async {
                            guard let self, !self.engineReady else { return }
                            self.engineReady = true
                            self.readyURL = url
                            self.webView.load(URLRequest(url: url))
                        }
                    }
                }
            }
        }

        proc.terminationHandler = { [weak self] p in
            pipe.fileHandleForReading.readabilityHandler = nil
            DispatchQueue.main.async {
                guard let self else { return }
                if !self.engineReady {
                    self.showLoadingSplash(
                        message: "Hunt engine exited early (code \(p.terminationStatus)). Check ~/.hunt-desktop/desktop.log for details."
                    )
                }
            }
        }

        do {
            try proc.run()
        } catch {
            showLoadingSplash(message: "Failed to launch Hunt engine: \(error.localizedDescription)")
        }
    }

    private func stopEmbeddedEngine() {
        guard let proc = engineProcess, proc.isRunning else { return }
        proc.terminate()
        let deadline = Date().addingTimeInterval(2.5)
        while proc.isRunning && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.05)
        }
        if proc.isRunning {
            kill(proc.processIdentifier, SIGKILL)
        }
    }

    // MARK: - Native Finder Open Panel, CoreLocation & Export Save Bridges

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        switch message.name {
        case "huntPickPath":
            let panel = NSOpenPanel()
            panel.title = "Open Hunt Capture (Walk Folder, map.db, .zip, .rec.gz, or .srf)"
            panel.canChooseFiles = true
            panel.canChooseDirectories = true
            panel.allowsMultipleSelection = false
            panel.beginSheetModal(for: window) { [weak self] resp in
                guard resp == .OK, let path = panel.url?.path, let self else { return }
                if let data = try? JSONSerialization.data(withJSONObject: [path]),
                   let arrJson = String(data: data, encoding: .utf8) {
                    self.webView.evaluateJavaScript("window.__huntPathPicked && window.__huntPathPicked(\(arrJson)[0]);")
                }
            }
        case "huntLocateMe":
            requestCurrentLocation()
        case "huntSaveExport":
            guard let dict = message.body as? [String: Any],
                  let relPath = dict["url"] as? String,
                  let base = readyURL,
                  let fullURL = URL(string: relPath, relativeTo: base) else { return }
            let suggested = (dict["filename"] as? String) ?? "hunt-export.txt"
            saveExportFromLoopback(url: fullURL, suggestedFilename: suggested)
        default:
            break
        }
    }

    private func requestCurrentLocation() {
        let mgr = locationManager ?? CLLocationManager().also {
            $0.delegate = self
            $0.desiredAccuracy = kCLLocationAccuracyHundredMeters
        }
        locationManager = mgr
        pendingLocationRequest = true
        if let cached = mgr.location, abs(cached.timestamp.timeIntervalSinceNow) < 300 {
            deliverLocation(cached)
        }
        mgr.requestWhenInUseAuthorization()
        mgr.requestLocation()
    }

    private func deliverLocation(_ loc: CLLocation) {
        pendingLocationRequest = false
        let lat = loc.coordinate.latitude
        let lon = loc.coordinate.longitude
        let acc = max(10.0, loc.horizontalAccuracy)
        webView.evaluateJavaScript("window.__huntLocated && window.__huntLocated(\(lat), \(lon), \(acc));")
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let latest = locations.last else { return }
        Task { @MainActor in
            self.deliverLocation(latest)
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        let msg = error.localizedDescription
        Task { @MainActor in
            guard self.pendingLocationRequest else { return }
            self.pendingLocationRequest = false
            if let data = try? JSONSerialization.data(withJSONObject: [msg]),
               let arr = String(data: data, encoding: .utf8) {
                _ = try? await self.webView.evaluateJavaScript("window.__huntLocateError && window.__huntLocateError(\(arr)[0]);")
            }
        }
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        if status == .authorizedAlways {
            Task { @MainActor in
                if self.pendingLocationRequest {
                    manager.requestLocation()
                }
            }
        }
    }

    private func saveExportFromLoopback(url: URL, suggestedFilename: String) {
        let panel = NSSavePanel()
        panel.title = "Save Hunt Export"
        panel.nameFieldStringValue = suggestedFilename
        panel.directoryURL = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
        panel.beginSheetModal(for: window) { [weak self] resp in
            guard resp == .OK, let dest = panel.url else { return }
            URLSession.shared.dataTask(with: url) { data, _, err in
                DispatchQueue.main.async {
                    guard let self else { return }
                    if let data, err == nil {
                        do {
                            try data.write(to: dest)
                            if let encoded = try? JSONSerialization.data(withJSONObject: [dest.lastPathComponent]),
                               let arr = String(data: encoded, encoding: .utf8) {
                                self.webView.evaluateJavaScript("window.__huntExportSaved && window.__huntExportSaved(\(arr)[0]);")
                            }
                        } catch {
                            self.webView.evaluateJavaScript("window.__huntExportError && window.__huntExportError('Save failed');")
                        }
                    } else {
                        self.webView.evaluateJavaScript("window.__huntExportError && window.__huntExportError('Export fetch failed');")
                    }
                }
            }.resume()
        }
    }

    // MARK: - Native Downloads (WiGLE CSV, GeoJSON, KML, Morning Briefing .md)

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        preferences: WKWebpagePreferences,
        decisionHandler: @escaping @MainActor (WKNavigationActionPolicy, WKWebpagePreferences) -> Void
    ) {
        if let url = navigationAction.request.url, url.path.hasPrefix("/api/export/") {
            decisionHandler(.download, preferences)
            return
        }
        decisionHandler(.allow, preferences)
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationResponse: WKNavigationResponse,
        decisionHandler: @escaping @MainActor (WKNavigationResponsePolicy) -> Void
    ) {
        if let url = navigationResponse.response.url, url.path.hasPrefix("/api/export/") {
            decisionHandler(.download)
            return
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
        download.delegate = self
    }

    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
        download.delegate = self
    }

    func download(
        _ download: WKDownload,
        decideDestinationUsing response: URLResponse,
        suggestedFilename: String,
        completionHandler: @escaping @MainActor (URL?) -> Void
    ) {
        let panel = NSSavePanel()
        panel.title = "Save Hunt Export"
        panel.nameFieldStringValue = suggestedFilename.isEmpty ? "hunt-export.txt" : suggestedFilename
        panel.directoryURL = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
        panel.beginSheetModal(for: window) { resp in
            completionHandler(resp == .OK ? panel.url : nil)
        }
    }

    func downloadDidFinish(_ download: WKDownload) {
        // File saved cleanly via NSSavePanel
    }
}

private extension CLLocationManager {
    func also(_ block: (CLLocationManager) -> Void) -> CLLocationManager {
        block(self)
        return self
    }
}

@main
struct HuntDesktopMain {
    @MainActor
    static func main() {
        let app = NSApplication.shared
        app.setActivationPolicy(.regular)
        let delegate = HuntDesktopDelegate()
        app.delegate = delegate
        app.run()
    }
}
