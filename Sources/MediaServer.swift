import Foundation
import Network

/// Servidor HTTP mínimo: entrega a la TV solo el video y los subtítulos elegidos.
final class MediaServer {
    static let dlnaFeatures = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    private struct Resource {
        let file: URL
        let mime: String
        let caption: String?
    }

    private var listener: NWListener?
    private let queue = DispatchQueue(label: "servidor")
    private var resources: [String: Resource] = [:]
    private var port: UInt16 = 0

    func start() async throws {
        if port != 0 { return }
        let listener = try NWListener(using: .tcp, on: .any)
        self.listener = listener
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return connection.cancel() }
            connection.start(queue: self.queue)
            self.receive(connection, Data())
        }
        port = try await withCheckedThrowingContinuation { (result: CheckedContinuation<UInt16, Error>) in
            var pending = true
            listener.stateUpdateHandler = { state in
                guard pending else { return }
                switch state {
                case .ready:
                    pending = false
                    result.resume(returning: listener.port?.rawValue ?? 0)
                case .failed(let error), .waiting(let error):
                    pending = false
                    listener.cancel()
                    result.resume(throwing: error)
                default: break
                }
            }
            listener.start(queue: queue)
        }
        Log.add("Servidor local listo en el puerto \(port)")
    }

    /// Publica los archivos con una dirección aleatoria y retira los anteriores.
    func publish(video: URL, mime: String, subtitle: URL?, ip: String) -> (video: URL, subtitle: URL?) {
        let token = UUID().uuidString.lowercased()
        let base = "http://\(ip):\(port)"
        let videoPath = "/\(token)/video.\(video.pathExtension.lowercased())"
        let subtitlePath = "/\(token)/video.srt"
        queue.sync {
            resources = [videoPath: Resource(file: video, mime: mime,
                                             caption: subtitle == nil ? nil : base + subtitlePath)]
            if let subtitle {
                resources[subtitlePath] = Resource(file: subtitle, mime: "text/srt; charset=utf-8", caption: nil)
            }
        }
        return (URL(string: base + videoPath)!, subtitle == nil ? nil : URL(string: base + subtitlePath)!)
    }

    func clear() { queue.sync { resources = [:] } }

    // MARK: Peticiones

    private func receive(_ connection: NWConnection, _ previous: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 16384) { [weak self] data, _, done, error in
            guard let self else { return connection.cancel() }
            var buffer = previous
            if let data { buffer.append(data) }
            if let end = buffer.range(of: Data("\r\n\r\n".utf8)) {
                self.respond(connection, String(decoding: buffer[..<end.lowerBound], as: UTF8.self))
            } else if done || error != nil || buffer.count > 65536 {
                connection.cancel()
            } else {
                self.receive(connection, buffer)
            }
        }
    }

    private func respond(_ connection: NWConnection, _ request: String) {
        let lines = request.components(separatedBy: "\r\n")
        let first = lines[0].split(separator: " ")
        guard first.count >= 2, first[0] == "GET" || first[0] == "HEAD" else {
            return finish(connection, "405 Method Not Allowed")
        }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        let target = String(first[1])
        let path = target.hasPrefix("http") ? (URL(string: target)?.path ?? "") : target
        guard let resource = resources[path], let handle = try? FileHandle(forReadingFrom: resource.file),
              let size = try? handle.seekToEnd() else {
            Log.add("Petición no encontrada")
            return finish(connection, "404 Not Found")
        }
        Log.add("La TV pide \(first[0]) .\(resource.file.pathExtension) \(headers["range"] ?? "completo")")

        var start: UInt64 = 0
        var length = size
        var status = "200 OK"
        var extra = ""
        if let header = headers["range"] {
            guard let range = MediaServer.parseRange(header, size: size) else {
                try? handle.close()
                return finish(connection, "416 Range Not Satisfiable", "Content-Range: bytes */\(size)\r\n")
            }
            start = range.lowerBound
            length = range.upperBound - range.lowerBound + 1
            status = "206 Partial Content"
            extra += "Content-Range: bytes \(range.lowerBound)-\(range.upperBound)/\(size)\r\n"
        }
        // Samsung pregunta por los subtítulos con esta cabecera propia.
        if let caption = resource.caption { extra += "CaptionInfo.sec: \(caption)\r\n" }
        let head = "HTTP/1.1 \(status)\r\nContent-Type: \(resource.mime)\r\nContent-Length: \(length)\r\nAccept-Ranges: bytes\r\n\(extra)transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: \(MediaServer.dlnaFeatures)\r\nConnection: close\r\n\r\n"
        let isHead = first[0] == "HEAD"
        connection.send(content: Data(head.utf8), completion: .contentProcessed { [weak self] error in
            guard let self, error == nil, !isHead, (try? handle.seek(toOffset: start)) != nil else {
                try? handle.close()
                return self?.close(connection) ?? connection.cancel()
            }
            self.pump(connection, handle, length)
        })
    }

    /// Envía por bloques y espera a que cada uno salga, para no cargar la película en memoria.
    private func pump(_ connection: NWConnection, _ handle: FileHandle, _ remaining: UInt64) {
        guard remaining > 0,
              let data = try? handle.read(upToCount: Int(min(remaining, 262_144))), !data.isEmpty else {
            try? handle.close()
            return close(connection)
        }
        connection.send(content: data, completion: .contentProcessed { [weak self] error in
            guard let self, error == nil else {
                try? handle.close()
                return connection.cancel()
            }
            self.pump(connection, handle, remaining - UInt64(data.count))
        })
    }

    private func finish(_ connection: NWConnection, _ status: String, _ extra: String = "") {
        let head = "HTTP/1.1 \(status)\r\n\(extra)Content-Length: 0\r\nConnection: close\r\n\r\n"
        connection.send(content: Data(head.utf8), completion: .contentProcessed { [weak self] _ in
            self?.close(connection) ?? connection.cancel()
        })
    }

    private func close(_ connection: NWConnection) {
        connection.send(content: nil, contentContext: .finalMessage, isComplete: true,
                        completion: .contentProcessed { _ in connection.cancel() })
    }

    static func parseRange(_ header: String, size: UInt64) -> ClosedRange<UInt64>? {
        guard size > 0, header.lowercased().hasPrefix("bytes=") else { return nil }
        let parts = header.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 2 else { return nil }
        if parts[0].isEmpty {
            guard let last = UInt64(parts[1]), last > 0 else { return nil }
            return (size - min(last, size))...(size - 1)
        }
        guard let start = UInt64(parts[0]), start < size else { return nil }
        if parts[1].isEmpty { return start...(size - 1) }
        guard let end = UInt64(parts[1]), end >= start else { return nil }
        return start...min(end, size - 1)
    }

    // MARK: Tipos de archivo

    static let types: [String: [String]] = [
        "mp4": ["video/mp4"], "m4v": ["video/mp4", "video/x-m4v"],
        "mov": ["video/quicktime", "video/mp4"],
        "mkv": ["video/x-mkv", "video/x-matroska"],
        "avi": ["video/x-msvideo", "video/avi", "video/x-avi", "video/x-divx"],
        "ts": ["video/vnd.dlna.mpeg-tts", "video/mp2t", "video/mpeg"],
        "m2ts": ["video/vnd.dlna.mpeg-tts", "video/mp2t", "video/mpeg"],
        "mpg": ["video/mpeg"], "mpeg": ["video/mpeg"],
        "wmv": ["video/x-ms-wmv"]
    ]

    /// Usa el nombre de tipo que la propia TV anuncia, si lo hay.
    static func mime(for file: URL, accepted: [String]) -> String {
        let options = types[file.pathExtension.lowercased()] ?? ["video/mp4"]
        return options.first { accepted.contains($0) } ?? options[0]
    }
}
