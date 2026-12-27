import Foundation

// MARK: - Errores

struct AppError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

// MARK: - Televisor (UPnP MediaRenderer)

struct Renderer: Identifiable, Hashable {
    let id: String
    let name: String
    let manufacturer: String
    let model: String
    let host: String
    let avTransport: URL
    let renderingControl: URL?
    let connectionManager: URL?
}

// MARK: - Búsqueda SSDP

enum Discovery {
    static let multicastHost = "239.255.255.250"

    /// Busca televisores en la red. Si se indica `ip`, pregunta solo a ese equipo.
    static func search(ip: String? = nil, seconds: Double = 5) async -> [Renderer] {
        let locations = await Task.detached { ssdp(ip: ip, seconds: seconds) }.value
        Log.add("SSDP: \(locations.count) descripciones encontradas")
        var found: [String: Renderer] = [:]
        await withTaskGroup(of: Renderer?.self) { group in
            for url in locations {
                group.addTask {
                    do { return try await describe(url) } catch {
                        Log.add("No se pudo leer \(url): \(error.localizedDescription)")
                        return nil
                    }
                }
            }
            for await item in group {
                if let item { found[item.id] = item }
            }
        }
        return found.values.sorted { $0.name < $1.name }
    }

    /// Lee la descripción XML de un equipo. Devuelve nil si no es un reproductor.
    static func describe(_ url: URL) async throws -> Renderer? {
        var request = URLRequest(url: url)
        request.timeoutInterval = 5
        let (data, _) = try await URLSession.shared.data(for: request)
        let doc = try XMLDocument(data: data)
        let name = text(doc, "friendlyName")
        let maker = text(doc, "manufacturer")
        let model = text(doc, "modelName")

        func control(_ service: String) throws -> URL? {
            let path = "//*[local-name()='service'][*[local-name()='serviceType' and contains(., ':\(service):')]]/*[local-name()='controlURL']"
            guard let value = try doc.nodes(forXPath: path).first?.stringValue?
                .trimmingCharacters(in: .whitespacesAndNewlines) else { return nil }
            return URL(string: value, relativeTo: url)?.absoluteURL
        }
        guard let av = try control("AVTransport") else {
            Log.add("Equipo sin reproductor DLNA: \(name) [\(maker) \(model)]")
            return nil
        }
        Log.add("TV encontrada: \(name) [\(maker) \(model)] \(url)")
        let udn = text(doc, "UDN")
        return Renderer(id: udn.isEmpty ? url.absoluteString : udn,
                        name: name.isEmpty ? (url.host ?? "TV") : name,
                        manufacturer: maker, model: model, host: url.host ?? "",
                        avTransport: av,
                        renderingControl: try control("RenderingControl"),
                        connectionManager: try control("ConnectionManager"))
    }

    private static func text(_ doc: XMLDocument, _ tag: String) -> String {
        let node = try? doc.nodes(forXPath: "(//*[local-name()='\(tag)'])[1]").first
        return node?.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    }

    /// Direcciones IPv4 activas de esta Mac (WiFi, Ethernet...).
    static func localAddresses() -> [in_addr] {
        var result: [in_addr] = []
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0 else { return [] }
        defer { freeifaddrs(list) }
        var item = list
        while let current = item {
            item = current.pointee.ifa_next
            let flags = Int32(current.pointee.ifa_flags)
            guard flags & IFF_UP != 0, flags & IFF_LOOPBACK == 0, flags & IFF_MULTICAST != 0,
                  let address = current.pointee.ifa_addr,
                  address.pointee.sa_family == sa_family_t(AF_INET) else { continue }
            result.append(address.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr })
        }
        return result
    }

    private static func makeAddress(_ host: String, _ port: UInt16) -> sockaddr_in? {
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = port.bigEndian
        return inet_pton(AF_INET, host, &address.sin_addr) == 1 ? address : nil
    }

    static func ipString(_ address: in_addr) -> String {
        var copy = address
        var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
        inet_ntop(AF_INET, &copy, &buffer, socklen_t(INET_ADDRSTRLEN))
        return String(cString: buffer)
    }

    private static func ssdp(ip: String?, seconds: Double) -> [URL] {
        guard var target = makeAddress(ip ?? multicastHost, 1900) else { return [] }
        var sockets: [Int32] = []
        // Un socket por interfaz: con WiFi y Ethernet (o VPN) a la vez, macOS elegiría solo una.
        let interfaces: [in_addr?] = ip == nil ? localAddresses().map { $0 } : [nil]
        for interface in interfaces {
            let fd = socket(AF_INET, SOCK_DGRAM, 0)
            guard fd >= 0 else { continue }
            if var address = interface {
                setsockopt(fd, IPPROTO_IP, IP_MULTICAST_IF, &address, socklen_t(MemoryLayout<in_addr>.size))
                var ttl: UInt8 = 2
                setsockopt(fd, IPPROTO_IP, IP_MULTICAST_TTL, &ttl, 1)
                Log.add("Buscando desde \(ipString(address))")
            }
            sockets.append(fd)
        }
        defer { sockets.forEach { close($0) } }
        guard !sockets.isEmpty else {
            Log.add("Esta Mac no tiene ninguna red activa")
            return []
        }

        let types = ["urn:schemas-upnp-org:device:MediaRenderer:1",
                     "urn:schemas-upnp-org:service:AVTransport:1", "ssdp:all"]
        var locations: [URL] = []
        let start = Date()
        var rounds = 0
        while Date().timeIntervalSince(start) < seconds {
            // UDP puede perder paquetes: se repite la pregunta tres veces.
            if rounds < 3, Date().timeIntervalSince(start) >= Double(rounds) {
                rounds += 1
                for fd in sockets {
                    for type in types {
                        let message = "M-SEARCH * HTTP/1.1\r\nHOST: \(multicastHost):1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: \(type)\r\n\r\n"
                        let bytes = Array(message.utf8)
                        let sent = withUnsafePointer(to: &target) {
                            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                                sendto(fd, bytes, bytes.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                            }
                        }
                        if sent < 0 { Log.add("Error al buscar: \(String(cString: strerror(errno)))") }
                    }
                }
            }
            var polls = sockets.map { pollfd(fd: $0, events: Int16(POLLIN), revents: 0) }
            guard poll(&polls, nfds_t(polls.count), 250) > 0 else { continue }
            for item in polls where item.revents & Int16(POLLIN) != 0 {
                var buffer = [UInt8](repeating: 0, count: 8192)
                var from = sockaddr_in()
                var length = socklen_t(MemoryLayout<sockaddr_in>.size)
                let count = withUnsafeMutablePointer(to: &from) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        recvfrom(item.fd, &buffer, buffer.count, 0, $0, &length)
                    }
                }
                guard count > 0 else { continue }
                let reply = String(decoding: buffer[0..<count], as: UTF8.self)
                // Solo se acepta una descripción alojada en el mismo equipo que respondió.
                if let url = location(in: reply), url.host == ipString(from.sin_addr), !locations.contains(url) {
                    locations.append(url)
                }
            }
        }
        return locations
    }

    static func location(in reply: String) -> URL? {
        for line in reply.components(separatedBy: "\r\n") where line.lowercased().hasPrefix("location:") {
            guard let url = URL(string: line.dropFirst(9).trimmingCharacters(in: .whitespaces)),
                  url.scheme == "http" else { return nil }
            return url
        }
        return nil
    }

    /// IP de esta Mac vista desde la TV: es la que se pone en la dirección del video.
    static func localIP(toward host: String) -> String? {
        guard var target = makeAddress(host, 1900) else { return nil }
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return nil }
        defer { close(fd) }
        let size = socklen_t(MemoryLayout<sockaddr_in>.size)
        let connected = withUnsafePointer(to: &target) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { connect(fd, $0, size) }
        }
        guard connected == 0 else { return nil }
        var local = sockaddr_in()
        var length = size
        let ok = withUnsafeMutablePointer(to: &local) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(fd, $0, &length) }
        }
        return ok == 0 ? ipString(local.sin_addr) : nil
    }
}

// MARK: - Órdenes a la TV (SOAP)

struct Position {
    var current: Double
    var duration: Double
}

struct Controller {
    let tv: Renderer

    func call(_ url: URL, _ service: String, _ action: String,
              _ arguments: [(String, String)] = []) async throws -> [String: String] {
        let type = "urn:schemas-upnp-org:service:\(service):1"
        let inner = arguments.map { "<\($0.0)>\(escape($0.1))</\($0.0)>" }.joined()
        let body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:\(action) xmlns:u=\"\(type)\">\(inner)</u:\(action)></s:Body></s:Envelope>"
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = 10
        request.setValue("text/xml; charset=\"utf-8\"", forHTTPHeaderField: "Content-Type")
        request.setValue("\"\(type)#\(action)\"", forHTTPHeaderField: "SOAPACTION")
        request.httpBody = Data(body.utf8)
        let (data, response) = try await URLSession.shared.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        var values: [String: String] = [:]
        if let doc = try? XMLDocument(data: data), let nodes = try? doc.nodes(forXPath: "//*[not(*)]") {
            for node in nodes { if let key = node.localName { values[key] = node.stringValue ?? "" } }
        }
        guard status == 200 else {
            let code = values["errorCode"] ?? "HTTP \(status)"
            let detail = values["errorDescription"] ?? ""
            Log.add("\(action) rechazado: \(code) \(detail)")
            throw AppError("La TV rechazó la orden \(action) (\(code) \(detail))")
        }
        return values
    }

    private func av(_ action: String, _ extra: [(String, String)] = []) async throws -> [String: String] {
        try await call(tv.avTransport, "AVTransport", action, [("InstanceID", "0")] + extra)
    }

    /// Tipos de archivo que la TV dice aceptar.
    func acceptedTypes() async -> [String] {
        guard let url = tv.connectionManager,
              let sink = try? await call(url, "ConnectionManager", "GetProtocolInfo")["Sink"] else { return [] }
        var types: [String] = []
        for entry in sink.split(separator: ",") {
            let parts = entry.split(separator: ":", omittingEmptySubsequences: false)
            guard parts.count >= 3 else { continue }
            let type = parts[2].lowercased()
            if !types.contains(type) { types.append(type) }
        }
        Log.add("Formatos que acepta la TV: \(types.joined(separator: ", "))")
        return types
    }

    func load(video: URL, title: String, mime: String, size: Int64, subtitle: URL?) async throws {
        _ = try? await av("Stop")
        var extra = ""
        if let subtitle {
            let url = escape(subtitle.absoluteString)
            extra = "<sec:CaptionInfoEx sec:type=\"srt\">\(url)</sec:CaptionInfoEx><sec:CaptionInfo sec:type=\"srt\">\(url)</sec:CaptionInfo><res protocolInfo=\"http-get:*:text/srt:*\">\(url)</res>"
        }
        let metadata = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:sec=\"http://www.sec.co.kr/\"><item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>\(escape(title))</dc:title><upnp:class>object.item.videoItem.movie</upnp:class><res protocolInfo=\"http-get:*:\(mime):\(MediaServer.dlnaFeatures)\" size=\"\(size)\">\(escape(video.absoluteString))</res>\(extra)</item></DIDL-Lite>"
        _ = try await av("SetAVTransportURI", [("CurrentURI", video.absoluteString),
                                               ("CurrentURIMetaData", metadata)])
    }

    /// Algunas TV tardan un momento en aceptar Play tras cargar el video.
    func play() async throws {
        var attempt = 0
        while true {
            do { _ = try await av("Play", [("Speed", "1")]); return } catch let error as AppError {
                attempt += 1
                if attempt >= 5 { throw error }
                try await Task.sleep(nanoseconds: 600_000_000)
            }
        }
    }

    func pause() async throws { _ = try await av("Pause") }
    func stop() async throws { _ = try await av("Stop") }

    func seek(_ seconds: Double) async throws {
        _ = try await av("Seek", [("Unit", "REL_TIME"), ("Target", formatTime(seconds))])
    }

    func state() async throws -> String {
        try await av("GetTransportInfo")["CurrentTransportState"] ?? ""
    }

    func position() async throws -> Position {
        let info = try await av("GetPositionInfo")
        return Position(current: parseTime(info["RelTime"] ?? ""), duration: parseTime(info["TrackDuration"] ?? ""))
    }

    func volume() async throws -> Int? {
        guard let url = tv.renderingControl else { return nil }
        let result = try await call(url, "RenderingControl", "GetVolume", [("InstanceID", "0"), ("Channel", "Master")])
        return Int(result["CurrentVolume"] ?? "")
    }

    func setVolume(_ value: Int) async throws {
        guard let url = tv.renderingControl else { return }
        _ = try await call(url, "RenderingControl", "SetVolume",
                           [("InstanceID", "0"), ("Channel", "Master"), ("DesiredVolume", String(value))])
    }
}

// MARK: - Utilidades

func escape(_ text: String) -> String {
    // macOS guarda las tildes separadas de la letra; las TV las esperan unidas.
    text.precomposedStringWithCanonicalMapping
        .replacingOccurrences(of: "&", with: "&amp;")
        .replacingOccurrences(of: "<", with: "&lt;")
        .replacingOccurrences(of: ">", with: "&gt;")
        .replacingOccurrences(of: "\"", with: "&quot;")
}

func formatTime(_ seconds: Double) -> String {
    let total = max(0, Int(seconds))
    return String(format: "%02d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
}

func parseTime(_ text: String) -> Double {
    let parts = text.split(separator: ":").map { Double($0) }
    guard parts.count == 3, let h = parts[0], let m = parts[1], let s = parts[2] else { return 0 }
    return h * 3600 + m * 60 + s
}

enum Log {
    static let file = FileManager.default.homeDirectoryForCurrentUser
        .appendingPathComponent("Library/Logs/EnviaTV.log")
    private static let queue = DispatchQueue(label: "log")
    private static var lines: [String] = []
    static var echo = false

    static func add(_ message: String) {
        queue.async {
            let formatter = DateFormatter()
            formatter.dateFormat = "HH:mm:ss"
            lines.append("\(formatter.string(from: Date())) \(message)")
            if lines.count > 1000 { lines.removeFirst(200) }
            if echo { print(message); fflush(stdout) }
            try? lines.joined(separator: "\n").write(to: file, atomically: true, encoding: .utf8)
        }
    }

    static var text: String { queue.sync { lines.joined(separator: "\n") } }
}
