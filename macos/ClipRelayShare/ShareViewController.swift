// Finder / app "Share" menu extension: hands the shared files to the ClipRelay menu bar
// app (via a cliprelay://send?path=… link), which transfers them to the paired phone.
// The extension is sandboxed and cannot reach the BLE session itself; the main app is
// not sandboxed and reads the paths directly.

import Cocoa

@objc(ShareViewController)
final class ShareViewController: NSViewController {
    override var nibName: NSNib.Name? { nil }

    override func loadView() {
        view = NSView(frame: NSRect(x: 0, y: 0, width: 1, height: 1))
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        let items = (extensionContext?.inputItems as? [NSExtensionItem]) ?? []
        let providers = items.flatMap { $0.attachments ?? [] }
        let group = DispatchGroup()
        let lock = NSLock()
        var paths: [String] = []

        for provider in providers where provider.hasItemConformingToTypeIdentifier("public.file-url") {
            group.enter()
            provider.loadItem(forTypeIdentifier: "public.file-url", options: nil) { item, _ in
                var url: URL?
                if let data = item as? Data {
                    url = URL(dataRepresentation: data, relativeTo: nil)
                } else if let u = item as? URL {
                    url = u
                } else if let s = item as? String {
                    url = URL(string: s)
                }
                if let url, url.isFileURL {
                    lock.lock()
                    paths.append(url.path)
                    lock.unlock()
                }
                group.leave()
            }
        }

        group.notify(queue: .main) { [weak self] in
            if !paths.isEmpty {
                var components = URLComponents()
                components.scheme = "cliprelay"
                components.host = "send"
                components.queryItems = paths.map { URLQueryItem(name: "path", value: $0) }
                if let url = components.url {
                    NSWorkspace.shared.open(url)
                }
            }
            self?.extensionContext?.completeRequest(returningItems: nil, completionHandler: nil)
        }
    }
}
