import AppKit
import SwiftUI
import UniformTypeIdentifiers

@main
enum Main {
    static func main() {
        let arguments = CommandLine.arguments
        if let index = arguments.firstIndex(of: "--probar") {
            CommandLineTest.run(Array(arguments[(index + 1)...]))
        } else {
            EnviaTVApp.main()
        }
    }
}

struct EnviaTVApp: App {
    @StateObject private var model = Player()
    var body: some Scene {
        WindowGroup("EnviaTV") {
            ContentView().environmentObject(model)
        }
        .windowResizability(.contentSize)
    }
}

// MARK: - Lógica

@MainActor
final class Player: ObservableObject {
    @Published var tvs: [Renderer] = []
    @Published var selectedID: String?
    @Published var searching = false
    @Published var manualIP = ""
    @Published var video: URL?
    @Published var subtitle: URL?
    @Published var status = "Busca tu TV para empezar."
    @Published var isError = false
    @Published var busy = false
    @Published var active = false
    @Published var paused = false
    @Published var position = 0.0
    @Published var duration = 0.0
    @Published var volume = 0.0
    @Published var hasVolume = false
    var dragging = false

    private let server = MediaServer()
    private var current: Controller?
    private var monitor: Task<Void, Never>?
    private var awake: NSObjectProtocol?

    var selected: Renderer? { tvs.first { $0.id == selectedID } }

    func say(_ message: String, error: Bool = false) {
        status = message
        isError = error
        Log.add(message)
    }

    func search() {
        guard !searching else { return }
        searching = true
        let ip = manualIP.trimmingCharacters(in: .whitespaces)
        say("Buscando televisores…")
        Task {
            let found = await Discovery.search(ip: ip.isEmpty ? nil : ip)
            tvs = found
            if selected == nil { selectedID = found.first?.id }
            searching = false
            if found.isEmpty {
                say("No encontré ninguna TV. Comprueba que esté encendida y en la misma red que esta Mac.", error: true)
            } else {
                say("Encontré \(found.count) \(found.count == 1 ? "televisor" : "televisores"). Elige un video y pulsa Enviar.")
            }
        }
    }

    func choose(_ url: URL) {
        if url.pathExtension.lowercased() == "srt" { subtitle = url; return }
        guard MediaServer.types[url.pathExtension.lowercased()] != nil else {
            say("Formato no admitido: .\(url.pathExtension)", error: true)
            return
        }
        video = url
        let sibling = url.deletingPathExtension().appendingPathExtension("srt")
        subtitle = FileManager.default.fileExists(atPath: sibling.path) ? sibling : nil
    }

    func pickVideo() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = MediaServer.types.keys.compactMap { UTType(filenameExtension: $0) }
        if panel.runModal() == .OK, let url = panel.url { choose(url) }
    }

    func pickSubtitle() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [UTType(filenameExtension: "srt")].compactMap { $0 }
        if panel.runModal() == .OK, let url = panel.url { subtitle = url }
    }

    func send() {
        guard let tv = selected, let video, !busy else { return }
        busy = true
        monitor?.cancel()
        say("Enviando a \(tv.name)… Si la TV pide permiso, acéptalo con el control remoto.")
        Task {
            defer { busy = false }
            do {
                let controller = Controller(tv: tv)
                try await Sender.start(controller, server: server, video: video, subtitle: subtitle)
                current = controller
                active = true
                paused = false
                position = 0
                duration = 0
                if awake == nil {
                    awake = ProcessInfo.processInfo.beginActivity(
                        options: [.userInitiated, .idleSystemSleepDisabled], reason: "Enviando video a la TV")
                }
                if let level = try? await controller.volume() {
                    volume = Double(level)
                    hasVolume = true
                } else { hasVolume = false }
                say("Reproduciendo en \(tv.name).")
                watch(controller)
            } catch {
                say(error.localizedDescription, error: true)
            }
        }
    }

    private func watch(_ controller: Controller) {
        monitor = Task {
            var started = false
            var idle = 0
            var failures = 0
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                if Task.isCancelled { return }
                do {
                    let state = try await controller.state()
                    let place = try await controller.position()
                    if Task.isCancelled { return }
                    failures = 0
                    if !dragging { position = place.current }
                    duration = place.duration
                    paused = state == "PAUSED_PLAYBACK"
                    if state == "PLAYING" || paused { started = true; idle = 0 }
                    if state == "STOPPED" || state == "NO_MEDIA_PRESENT" { idle += 1 }
                    if idle >= (started ? 2 : 15) {
                        if started { say("La reproducción terminó.") }
                        else { say("La TV no llegó a reproducir el video. Puede que no admita su formato.", error: true) }
                        end()
                        return
                    }
                } catch {
                    if Task.isCancelled { return }
                    failures += 1
                    if failures >= 10 {
                        say("Se perdió la conexión con la TV.", error: true)
                        end()
                        return
                    }
                }
            }
        }
    }

    private func end() {
        monitor?.cancel()
        monitor = nil
        active = false
        paused = false
        position = 0
        current = nil
        server.clear()
        if let awake { ProcessInfo.processInfo.endActivity(awake) }
        awake = nil
    }

    private func order(_ work: @escaping (Controller) async throws -> Void) {
        guard let current else { return }
        Task {
            do { try await work(current) } catch { say(error.localizedDescription, error: true) }
        }
    }

    func togglePause() {
        let wasPaused = paused
        paused.toggle()
        order { wasPaused ? try await $0.play() : try await $0.pause() }
    }

    func jump(_ delta: Double) { seek(position + delta) }

    func seek(_ target: Double) {
        let value = min(max(0, target), duration > 0 ? duration : target)
        position = value
        order { try await $0.seek(value) }
    }

    func applyVolume() {
        let value = Int(volume)
        order { try await $0.setVolume(value) }
    }

    func stop() {
        guard let controller = current else { return }
        end()
        say("Detenido.")
        Task { try? await controller.stop() }
    }

    func copyLog() {
        let system = ProcessInfo.processInfo.operatingSystemVersionString
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString("EnviaTV · macOS \(system)\n\(Log.text)", forType: .string)
        status = "Diagnóstico copiado. Pégalo en un mensaje para compartirlo."
        isError = false
    }
}

/// Pasos comunes a la ventana y a la prueba por Terminal.
enum Sender {
    static func start(_ controller: Controller, server: MediaServer, video: URL, subtitle: URL?) async throws {
        try await server.start()
        guard let ip = Discovery.localIP(toward: controller.tv.host) else {
            throw AppError("Esta Mac no tiene conexión con la TV.")
        }
        let accepted = await controller.acceptedTypes()
        let mime = MediaServer.mime(for: video, accepted: accepted)
        let size = (try? video.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
        Log.add("Enviando .\(video.pathExtension) como \(mime), \(size / 1_048_576) MB, subtítulos: \(subtitle == nil ? "no" : "sí")")
        let links = server.publish(video: video, mime: mime, subtitle: subtitle, ip: ip)
        try await controller.load(video: links.video, title: video.deletingPathExtension().lastPathComponent,
                                  mime: mime, size: Int64(size), subtitle: links.subtitle)
        try await controller.play()
    }
}

// MARK: - Ventana

struct ContentView: View {
    @EnvironmentObject var model: Player

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            GroupBox("1. Televisor") {
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        Picker("Televisor", selection: $model.selectedID) {
                            if model.tvs.isEmpty { Text("Ninguno").tag(String?.none) }
                            ForEach(model.tvs) { Text($0.name).tag(Optional($0.id)) }
                        }
                        .labelsHidden()
                        .disabled(model.tvs.isEmpty)
                        Button(model.searching ? "Buscando…" : "Buscar") { model.search() }
                            .disabled(model.searching)
                    }
                    TextField("IP de la TV (opcional, si no aparece)", text: $model.manualIP)
                        .onSubmit { model.search() }
                }
                .padding(6)
            }
            GroupBox("2. Video") {
                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        Text(model.video?.lastPathComponent ?? "Arrastra un video aquí o elígelo")
                            .lineLimit(1).truncationMode(.middle)
                            .foregroundStyle(model.video == nil ? .secondary : .primary)
                        Spacer()
                        Button("Elegir…") { model.pickVideo() }
                    }
                    HStack {
                        Text(model.subtitle?.lastPathComponent ?? "Sin subtítulos")
                            .lineLimit(1).truncationMode(.middle).foregroundStyle(.secondary)
                        Spacer()
                        if model.subtitle != nil { Button("Quitar") { model.subtitle = nil } }
                        Button("Subtítulos…") { model.pickSubtitle() }
                    }
                }
                .padding(6)
            }
            Button { model.send() } label: {
                Text(model.busy ? "Enviando…" : "Enviar a la TV").frame(maxWidth: .infinity)
            }
            .controlSize(.large)
            .buttonStyle(.borderedProminent)
            .disabled(model.selected == nil || model.video == nil || model.busy)

            if model.active { controls }

            HStack(alignment: .top) {
                Text(model.status)
                    .foregroundStyle(model.isError ? Color.red : Color.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer()
                Button("Copiar diagnóstico") { model.copyLog() }.controlSize(.small)
            }
            .font(.callout)
        }
        .padding(20)
        .frame(width: 480)
        .dropDestination(for: URL.self) { urls, _ in
            urls.forEach { model.choose($0) }
            return !urls.isEmpty
        }
        .onAppear { model.search() }
    }

    private var controls: some View {
        VStack(spacing: 10) {
            HStack {
                Text(formatTime(model.position)).monospacedDigit()
                Slider(value: $model.position, in: 0...max(model.duration, 1)) { editing in
                    model.dragging = editing
                    if !editing { model.seek(model.position) }
                }
                .disabled(model.duration == 0)
                .accessibilityLabel("Posición")
                Text(formatTime(model.duration)).monospacedDigit()
            }
            HStack(spacing: 16) {
                Button { model.jump(-10) } label: { Image(systemName: "gobackward.10") }.help("Retroceder 10 segundos")
                Button { model.togglePause() } label: { Image(systemName: model.paused ? "play.fill" : "pause.fill") }
                    .help(model.paused ? "Reanudar" : "Pausar")
                Button { model.jump(10) } label: { Image(systemName: "goforward.10") }.help("Avanzar 10 segundos")
                Button { model.stop() } label: { Image(systemName: "stop.fill") }.help("Detener")
                Spacer()
                if model.hasVolume {
                    Image(systemName: "speaker.wave.2")
                    Slider(value: $model.volume, in: 0...100) { editing in if !editing { model.applyVolume() } }
                        .frame(width: 120)
                        .accessibilityLabel("Volumen")
                }
            }
        }
    }
}

// MARK: - Prueba por Terminal

/// Uso: EnviaTV --probar <IP de la TV> <video> [subtítulos.srt]
enum CommandLineTest {
    static func run(_ arguments: [String]) {
        guard arguments.count >= 2 else {
            print("Uso: EnviaTV --probar <IP de la TV> <video> [subtitulos.srt]")
            exit(2)
        }
        Log.echo = true
        Task.detached {
            do {
                guard let tv = await Discovery.search(ip: arguments[0], seconds: 3).first else {
                    throw AppError("La TV no respondió")
                }
                let controller = Controller(tv: tv)
                let server = MediaServer()
                try await Sender.start(controller, server: server, video: URL(fileURLWithPath: arguments[1]),
                                       subtitle: arguments.count > 2 ? URL(fileURLWithPath: arguments[2]) : nil)
                try await Task.sleep(nanoseconds: 3_000_000_000)
                let place = try await controller.position()
                Log.add("Estado: \(try await controller.state()) \(formatTime(place.current)) de \(formatTime(place.duration))")
                try await controller.seek(65)
                try await controller.pause()
                Log.add("Tras pausar: \(try await controller.state())")
                if let level = try await controller.volume() {
                    try await controller.setVolume(level)
                    Log.add("Volumen: \(level)")
                }
                try await controller.stop()
                Log.add("PRUEBA CORRECTA")
                _ = Log.text
                exit(0)
            } catch {
                Log.add("PRUEBA FALLIDA: \(error.localizedDescription)")
                _ = Log.text
                exit(1)
            }
        }
        dispatchMain()
    }
}
