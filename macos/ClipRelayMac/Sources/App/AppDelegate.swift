// Core app delegate: wires together BLE, clipboard, pairing, and UI subsystems.

import AppKit
import Carbon
import CoreBluetooth
import CryptoKit
import os
import ServiceManagement
import Sparkle
import UserNotifications

private let appLogger = Logger(subsystem: "org.cliprelay", category: "App")

final class AppDelegate: NSObject, NSApplicationDelegate {
    private let updaterController: SPUStandardUpdaterController
    private let updaterDelegate = UpdaterDelegate()
    private let updaterDriverDelegate = UpdaterDriverDelegate()
    private let pairingManager = PairingManager()
    private let statusBarController: StatusBarController
    private let clipboardWriter = ClipboardWriter()
    private let notificationManager = ReceiveNotificationManager()
    private let pairingWindowController = PairingWindowController()

    override init() {
        updaterController = SPUStandardUpdaterController(
            startingUpdater: false, updaterDelegate: updaterDelegate, userDriverDelegate: updaterDriverDelegate)
        statusBarController = StatusBarController(updaterController: updaterController)
        super.init()
    }

    private var connectionController: ConnectionController!

    private var telemetryManager: TelemetryManager?
    private var clipboardMonitor: ClipboardMonitor?
    private var awaitingNewPairingConnection = false
    private var launchedAsLoginItem = false
    private var bluetoothOffDebounceTimer: Timer?
    private var lastWakeTime: Date?
    // A manual Bluetooth toggle surfaces the indicator immediately. The only debounce is for
    // the brief off→on cycle right after wake (sleep automations re-enabling Bluetooth): within
    // `wakeSettleWindow` of a wake we wait `bluetoothOffWakeDebounceDelay`, and `.poweredOn`
    // cancels it before the badge ever shows. See issue #61.
    private static let bluetoothOffWakeDebounceDelay: TimeInterval = 10.0
    private static let wakeSettleWindow: TimeInterval = 20.0

    func applicationDidFinishLaunching(_ notification: Notification) {
        launchedAsLoginItem = Self.isLaunchedAsLoginItem()
        // Start the Sparkle updater now that the app is fully launched.
        // Creating the controller with startingUpdater:false in init() and
        // deferring start to here avoids a race where the updater's scheduled
        // cycle fires before the runloop is running.
        updaterController.startUpdater()
        if updaterController.updater.automaticallyChecksForUpdates {
            updaterController.updater.checkForUpdatesInBackground()
        }

        UNUserNotificationCenter.current().delegate = updaterDriverDelegate
        notificationManager.requestAuthorization()
        pairingManager.removePendingDevices()
        enableLaunchAtLoginIfFirstRun()
        installSleepWakeObservers()

        updaterDriverDelegate.onUpdateAvailabilityChanged = { [weak self] in
            guard let self else { return }
            DispatchQueue.main.async {
                self.statusBarController.setAvailableUpdateVersion(
                    self.updaterDriverDelegate.availableUpdateVersion)
            }
        }
        statusBarController.onPairNewDeviceRequested = { [weak self] in
            self?.startPairing()
        }
        statusBarController.onSendFilesRequested = { [weak self] urls in
            self?.sendFiles(urls)
        }
        statusBarController.onForgetDeviceRequested = { [weak self] token in
            self?.forgetDevice(token: token)
        }
        statusBarController.onToggleLaunchAtLogin = {
            let service = SMAppService.mainApp
            do {
                if service.status == .enabled {
                    try service.unregister()
                } else {
                    try service.register()
                }
            } catch {
                appLogger.error("[App] Failed to toggle launch at login: \(error.localizedDescription)")
            }
        }
        statusBarController.isLaunchAtLoginEnabled = {
            SMAppService.mainApp.status == .enabled
        }
        statusBarController.onToggleImageSync = { [weak self] in
            self?.connectionController?.toggleImageSync()
        }
        statusBarController.onSkipSecretsEnabled = { [weak self] in
            // Text cached for reconnect-replay while the filter was off may be a
            // secret — drop it so it can't bypass the filter on reconnect.
            self?.connectionController?.clearPendingClipboard()
        }
        statusBarController.isImageSyncEnabled = { [weak self] in
            self?.connectionController?.isImageSyncEnabled ?? false
        }
        statusBarController.isDeviceConnected = { [weak self] in
            self?.connectionController?.isConnected ?? false
        }
        statusBarController.bleStateProvider = { [weak self] in
            if self?.connectionController?.isConnected == true { return "connected" }
            let isPaired = !(self?.pairingManager.loadDevices().isEmpty ?? true)
            return isPaired ? "searching" : "unpaired"
        }
        pairingWindowController.onDidClose = { [weak self] in
            self?.handlePairingWindowClosed()
        }

        // Set up ConnectionController (L2CAP)
        connectionController = ConnectionController(pairingManager: pairingManager)
        connectionController.delegate = self

        // Clipboard monitor triggers outbound sends via ConnectionController
        clipboardMonitor = ClipboardMonitor { [weak self] text in
            self?.connectionController?.sendClipboard(text)
        }
        clipboardMonitor?.onImageChange = { [weak self] imageData, contentType, _ in
            self?.connectionController?.sendImage(imageData, contentType: contentType)
        }

        // Start monitoring
        clipboardMonitor?.start()

        // Finder right-click → Services → "Send to Android with ClipRelay"
        NSApp.servicesProvider = self
        NSUpdateDynamicServices()

        // Refresh trusted device list in the menu
        refreshTrustedPeersMenu()

        // Anonymous usage check-ins
        telemetryManager = TelemetryManager { [weak self] in
            guard let self else { return .noPeering }
            if self.connectionController?.isConnected == true { return .activePeering }
            if !self.pairingManager.loadDevices().isEmpty { return .idlePeering }
            return .noPeering
        }
        telemetryManager?.start()

        // A manual launch (Finder/Spotlight/Dock) should always show visible UI,
        // because the menu bar icon can be hidden (e.g. under the notch). Login
        // autostart stays silent.
        if !launchedAsLoginItem {
            // Defer one runloop turn so the status item exists before the menu pops.
            DispatchQueue.main.async { [weak self] in
                self?.showEntryUI()
            }
        }
    }

    /// True when this launch came from the login item (autostart), detected via
    /// the kAELaunchedAsLogInItem property on the opening AppleEvent. The event
    /// is only current during applicationDidFinishLaunching, so the result is
    /// captured there into `launchedAsLoginItem`.
    private static func isLaunchedAsLoginItem() -> Bool {
        guard let event = NSAppleEventManager.shared().currentAppleEvent else { return false }
        return event.eventID == AEEventID(kAEOpenApplication)
            && event.paramDescriptor(forKeyword: AEKeyword(keyAEPropData))?.enumCodeValue
                == OSType(keyAELaunchedAsLogInItem)
    }

    /// Entry UI for launches/reopens where the user acted deliberately:
    /// unpaired opens pairing, paired shows the status menu at the cursor.
    private func showEntryUI() {
        NSApp.activate(ignoringOtherApps: true)
        if pairingManager.loadDevices().isEmpty {
            if !awaitingNewPairingConnection {
                startPairing()
            }
        } else {
            statusBarController.popUpMenuAtMouse()
        }
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        // Escape hatch when the menu bar icon is hidden (e.g. under the notch):
        // reopening the app from Finder/Launchpad shows the entry UI.
        showEntryUI()
        return true
    }

    /// Files opened with ClipRelay ("Open With", drag onto the app icon) and
    /// cliprelay://send?path=… links are sent to the connected phone(s).
    func application(_ application: NSApplication, open urls: [URL]) {
        var files: [URL] = []
        for url in urls {
            if url.isFileURL {
                files.append(url)
            } else if url.scheme == "cliprelay", url.host == "send",
                      let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems {
                files += items.filter { $0.name == "path" }.compactMap { $0.value }.map { URL(fileURLWithPath: $0) }
            }
        }
        sendFiles(files)
    }

    // MARK: - File sending

    /// Sends files to the connected phone(s). When invoked right after launch (Services,
    /// Share menu) the BLE link may still be coming up, so wait briefly for it.
    private func sendFiles(_ urls: [URL], attempt: Int = 0) {
        guard !urls.isEmpty else { return }
        guard connectionController?.isConnected == true else {
            if attempt < 15 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [weak self] in
                    self?.sendFiles(urls, attempt: attempt + 1)
                }
            } else {
                notificationManager.postNotice(
                    title: "No phone connected",
                    message: "Open ClipRelay on your Android phone and keep it nearby, then try again."
                )
            }
            return
        }
        connectionController.sendFiles(urls)
    }

    /// NSServices handler (NSMessage = sendFilesToAndroid in Info.plist).
    @objc func sendFilesToAndroid(_ pboard: NSPasteboard, userData: String?, error: AutoreleasingUnsafeMutablePointer<NSString?>?) {
        let urls = (pboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL]) ?? []
        if urls.isEmpty {
            error?.pointee = "No files to send" as NSString
            return
        }
        sendFiles(urls)
    }

    func applicationWillTerminate(_ notification: Notification) {
        bluetoothOffDebounceTimer?.invalidate()
        NSWorkspace.shared.notificationCenter.removeObserver(self)
        telemetryManager?.stop()
        clipboardMonitor?.stop()
        connectionController?.disconnect()
    }

    // MARK: - Launch at Login

    private func enableLaunchAtLoginIfFirstRun() {
        let key = "hasEnabledLaunchAtLogin"
        guard !UserDefaults.standard.bool(forKey: key) else { return }
        UserDefaults.standard.set(true, forKey: key)
        do {
            try SMAppService.mainApp.register()
            appLogger.notice("[App] Launch at login enabled on first run")
        } catch {
            appLogger.error("[App] Failed to enable launch at login: \(error.localizedDescription)")
        }
    }

    // MARK: - Pairing

    private func startPairing() {
        awaitingNewPairingConnection = true
        guard let info = connectionController.startPairing() else { return }
        pairingWindowController.showPairingQR(uri: info.uri)
        refreshTrustedPeersMenu()
    }

    private func handlePairingWindowClosed() {
        guard awaitingNewPairingConnection else { return }
        connectionController.cancelPairing()
        cancelPendingPairingFlow(removePendingDevice: true)
    }

    private func completePairing(deviceName: String?) {
        awaitingNewPairingConnection = false
        pairingWindowController.close()
        refreshTrustedPeersMenu()
    }

    private func cancelPendingPairingFlow(removePendingDevice: Bool) {
        awaitingNewPairingConnection = false
        if removePendingDevice {
            pairingManager.removePendingDevices()
        }
        refreshTrustedPeersMenu()
    }

    // MARK: - Device Management

    private func forgetDevice(token: String) {
        connectionController.forgetDevice(token: token) { [weak self] in
            self?.refreshTrustedPeersMenu()
        }
    }

    // MARK: - Bluetooth Alert

    private func installSleepWakeObservers() {
        // `Timer` deadlines survive sleep: after a long sleep the debounce can fire immediately on wake,
        // before CoreBluetooth delivers `.poweredOn`. Cancel on sleep so wake uses fresh callbacks only.
        NSWorkspace.shared.notificationCenter.addObserver(
            self,
            selector: #selector(handleSystemWillSleep),
            name: NSWorkspace.willSleepNotification,
            object: nil
        )
        NSWorkspace.shared.notificationCenter.addObserver(
            self,
            selector: #selector(handleSystemDidWake),
            name: NSWorkspace.didWakeNotification,
            object: nil
        )
    }

    @objc private func handleSystemWillSleep(_ notification: Notification) {
        bluetoothOffDebounceTimer?.invalidate()
        bluetoothOffDebounceTimer = nil
        statusBarController.setBluetoothWarning(nil)
    }

    @objc private func handleSystemDidWake(_ notification: Notification) {
        lastWakeTime = Date()
    }

    private func showBluetoothAlert(message: String, info: String) {
        let alert = NSAlert()
        alert.messageText = message
        alert.informativeText = info
        alert.alertStyle = .warning
        alert.addButton(withTitle: "Open Settings")
        alert.addButton(withTitle: "Dismiss")

        NSApp.activate(ignoringOtherApps: true)
        let response = alert.runModal()
        if response == .alertFirstButtonReturn {
            if let url = URL(string: "x-apple.systempreferences:com.apple.BluetoothSettings") {
                NSWorkspace.shared.open(url)
            }
        }
    }

    // MARK: - Menu Helpers

    private func refreshTrustedPeersMenu() {
        let devices = pairingManager.loadDevices()
        let peers = devices.map { device in
            PeerSummary(
                id: deviceStableID(token: device.sharedSecret),
                description: device.displayName,
                secret: device.sharedSecret,
                deviceTagHex: formattedDeviceTagHex(token: device.sharedSecret)
            )
        }
        .sorted { $0.description.localizedCaseInsensitiveCompare($1.description) == .orderedAscending }

        statusBarController.setTrustedPeers(peers)
    }

    private func deviceStableID(token: String) -> UUID {
        // Derive a stable UUID from the token for UI consistency
        let hash = SHA256.hash(data: Data(token.utf8))
        let bytes = Array(hash)
        return UUID(uuid: (
            bytes[0], bytes[1], bytes[2], bytes[3],
            bytes[4], bytes[5], bytes[6], bytes[7],
            bytes[8], bytes[9], bytes[10], bytes[11],
            bytes[12], bytes[13], bytes[14], bytes[15]
        ))
    }

    private func formattedDeviceTagHex(token: String) -> String? {
        guard let data = pairingManager.deviceTag(for: token) else { return nil }
        let hex = data.prefix(4).map { String(format: "%02X", $0) }.joined()
        return stride(from: 0, to: hex.count, by: 4).map { i in
            let start = hex.index(hex.startIndex, offsetBy: i)
            let end = hex.index(start, offsetBy: min(4, hex.count - i))
            return String(hex[start..<end])
        }.joined(separator: " ")
    }
}

// MARK: - ConnectionControllerDelegate

extension AppDelegate: ConnectionControllerDelegate {
    func didChangeState(connectedTokens: [String]) {
        statusBarController.setConnectedPeers(peerSummaries(for: connectedTokens))
    }

    private func peerSummaries(for tokens: [String]) -> [PeerSummary] {
        let devices = pairingManager.loadDevices()
        return tokens.compactMap { token in
            guard let device = devices.first(where: { $0.sharedSecret == token }) else { return nil }
            return PeerSummary(
                id: deviceStableID(token: token),
                description: device.displayName,
                secret: token,
                deviceTagHex: formattedDeviceTagHex(token: token)
            )
        }
    }

    func didReceiveClipboard(text: String) {
        clipboardWriter.writeText(text)
        notificationManager.postClipboardReceived(text: text)
        statusBarController.flashSyncIndicator()
    }

    func didReceiveImage(data: Data, contentType: String) {
        clipboardWriter.writeImage(data, contentType: contentType)
        statusBarController.flashSyncIndicator()
    }

    func didCompletePairing(deviceName: String?) {
        if awaitingNewPairingConnection {
            completePairing(deviceName: deviceName)
        }
    }

    func didEncounterError(error: ConnectionError) {
        switch error {
        case .versionMismatch:
            showBluetoothAlert(
                message: "App Update Required",
                info: "Your Android app needs to be updated to continue syncing. Update via Google Play."
            )
        case .peerRemovedPairing:
            showBluetoothAlert(
                message: "Potentially Stale Bluetooth Pairing",
                info: "macOS may be holding an outdated system Bluetooth pairing for this phone, which can block ClipRelay from connecting. Open Bluetooth settings, click the ⓘ next to the phone, choose \"Forget This Device,\" then pair again in ClipRelay."
            )
        default: break
        }
    }

    func didUpdateBluetoothState(state: CBManagerState) {
        switch state {
        case .poweredOn:
            bluetoothOffDebounceTimer?.invalidate()
            bluetoothOffDebounceTimer = nil
            statusBarController.setBluetoothWarning(nil)
        case .unauthorized:
            // Cancel a pending powered-off settle so it can't later overwrite this more
            // specific warning (and its Privacy-pane link) with the generic message.
            bluetoothOffDebounceTimer?.invalidate()
            bluetoothOffDebounceTimer = nil
            // Permission denied is a stable, genuinely actionable state: surface it
            // immediately. Clicking the menu row opens the Privacy settings pane.
            statusBarController.setBluetoothWarning("Allow Bluetooth access for ClipRelay") { [weak self] in
                self?.openBluetoothSettings(privacy: true)
            }
        case .poweredOff:
            // A manual/intentional disable surfaces immediately. The only case we debounce is
            // the brief off→on blink right after wake (sleep automations re-enabling Bluetooth):
            // there we wait, and `.poweredOn` cancels it before the badge ever shows. See #61.
            guard bluetoothOffDebounceTimer == nil else { break }
            let recentlyWoke = lastWakeTime.map { Date().timeIntervalSince($0) < Self.wakeSettleWindow } ?? false
            if recentlyWoke {
                bluetoothOffDebounceTimer = Timer.scheduledTimer(
                    withTimeInterval: Self.bluetoothOffWakeDebounceDelay, repeats: false
                ) { [weak self] _ in
                    guard let self else { return }
                    self.bluetoothOffDebounceTimer = nil
                    self.showBluetoothOffWarning()
                }
            } else {
                showBluetoothOffWarning()
            }
        default: break
        }
    }

    private func showBluetoothOffWarning() {
        statusBarController.setBluetoothWarning("Bluetooth is turned off - please enable Bluetooth for ClipRelay to resume sync.") { [weak self] in
            self?.openBluetoothSettings(privacy: false)
        }
    }

    private func openBluetoothSettings(privacy: Bool) {
        let target = privacy
            ? "x-apple.systempreferences:com.apple.preference.security?Privacy_Bluetooth"
            : "x-apple.systempreferences:com.apple.BluetoothSettings"
        if let url = URL(string: target) {
            NSWorkspace.shared.open(url)
        }
    }

    func didSyncClipboard(hash: String) {
        statusBarController.flashSyncIndicator()
    }

    func didChangeImageSyncSetting(enabled: Bool) {
        // Refresh the menu to update the checkmark
        if let cc = connectionController {
            statusBarController.setConnectedPeers(peerSummaries(for: cc.connectedTokens))
        }
    }

    func imageTransferFailed(reason: String) {
        // Logged by ConnectionController
    }

    func fileTransferProgress(transferId: String, name: String, bytes: Int64, total: Int64, outbound: Bool, peer: String?) {
        let pct = total > 0 ? Int((Double(bytes) / Double(total)) * 100) : 100
        let verb = outbound ? "Sending" : "Receiving"
        let size = ByteCountFormatter.string(fromByteCount: total, countStyle: .file)
        statusBarController.setFileTransferStatus(id: transferId, text: "\(verb) \(name) — \(pct)% of \(size)")
    }

    func fileTransferFinished(transferId: String, name: String, outbound: Bool, location: URL?, error: String?, peer: String?) {
        statusBarController.setFileTransferStatus(id: transferId, text: nil)
        if let error {
            notificationManager.postFileFailed(name: name, outbound: outbound, reason: error)
            return
        }
        statusBarController.flashSyncIndicator()
        if outbound {
            notificationManager.postFileSent(name: name, peer: peer)
        } else {
            notificationManager.postFileReceived(name: name, location: location, peer: peer)
        }
    }

    func fileTransferNotice(title: String, message: String) {
        notificationManager.postNotice(title: title, message: message)
    }
}
