// Posts macOS user notifications when clipboard text is received from Android.

import Foundation
import UserNotifications

final class ReceiveNotificationManager {
    func requestAuthorization() {
        // UNUserNotificationCenter requires a valid bundle identifier and crashes
        // with an NSAssertion if one is absent (e.g. when running the raw debug
        // binary outside an .app bundle).
        guard Bundle.main.bundleIdentifier != nil else { return }
        DispatchQueue.main.async {
            UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
        }
    }

    func postClipboardReceived(text: String) {
        guard Bundle.main.bundleIdentifier != nil else { return }
        let preview = String(text.prefix(80))
        let content = UNMutableNotificationContent()
        content.title = "Clipboard received from Android"
        content.body = preview
        content.sound = .default

        let request = UNNotificationRequest(
            identifier: "clipboard-received",
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(request)
    }

    static let fileReceivedCategory = "file-received"
    static let filePathKey = "filePath"

    /// Clicking the notification reveals the file in Finder (see UpdaterDriverDelegate).
    func postFileReceived(name: String, location: URL?, peer: String?) {
        guard Bundle.main.bundleIdentifier != nil else { return }
        let content = UNMutableNotificationContent()
        content.title = "Received from \(peer ?? "Android")"
        content.body = "\(name) — saved to Downloads"
        content.sound = .default
        content.categoryIdentifier = Self.fileReceivedCategory
        if let location { content.userInfo = [Self.filePathKey: location.path] }
        post(content)
    }

    func postFileSent(name: String, peer: String?) {
        guard Bundle.main.bundleIdentifier != nil else { return }
        let content = UNMutableNotificationContent()
        content.title = "Sent to \(peer ?? "Android")"
        content.body = name
        post(content)
    }

    func postFileFailed(name: String, outbound: Bool, reason: String) {
        guard Bundle.main.bundleIdentifier != nil else { return }
        let content = UNMutableNotificationContent()
        content.title = outbound ? "Could not send \(name)" : "Could not receive \(name)"
        content.body = reason
        content.sound = .default
        post(content)
    }

    func postNotice(title: String, message: String) {
        guard Bundle.main.bundleIdentifier != nil else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = message
        content.sound = .default
        post(content)
    }

    private func post(_ content: UNMutableNotificationContent) {
        let request = UNNotificationRequest(identifier: "file-\(UUID().uuidString)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request)
    }
}
