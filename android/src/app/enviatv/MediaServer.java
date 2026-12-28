package app.enviatv;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Servidor HTTP mínimo: entrega a la TV solo el video y los subtítulos elegidos. */
final class MediaServer {
    static final String FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";

    /** Archivo que se puede leer desde cualquier punto. */
    interface Source extends Closeable {
        long size();
        int read(byte[] buffer, int length, long position) throws IOException;
    }

    static final class Bytes implements Source {
        private final byte[] data;
        Bytes(byte[] data) { this.data = data; }
        public long size() { return data.length; }
        public int read(byte[] buffer, int length, long position) {
            int count = (int) Math.min(length, data.length - position);
            if (count > 0) System.arraycopy(data, (int) position, buffer, 0, count);
            return count;
        }
        public void close() { }
    }

    private static final class Resource {
        final Source source;
        final String mime, caption;
        Resource(Source source, String mime, String caption) {
            this.source = source;
            this.mime = mime;
            this.caption = caption;
        }
    }

    private volatile Map<String, Resource> resources = Collections.emptyMap();
    private final Set<Socket> open = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final ExecutorService pool = Executors.newCachedThreadPool(work -> {
        Thread thread = new Thread(work, "servidor");
        thread.setDaemon(true);
        return thread;
    });
    private ServerSocket listener;

    synchronized void start() throws IOException {
        if (listener != null) return;
        ServerSocket socket = new ServerSocket(0);
        listener = socket;
        pool.execute(() -> {
            while (true) {
                try {
                    Socket client = socket.accept();
                    pool.execute(() -> serve(client));
                } catch (IOException e) {
                    Dlna.log.accept("Servidor: " + e.getMessage());
                    if (socket.isClosed()) return;
                }
            }
        });
        Dlna.log.accept("Servidor local listo en el puerto " + socket.getLocalPort());
    }

    /** Publica los archivos con una dirección aleatoria. Devuelve {video, subtítulos o null}. */
    String[] publish(Source video, String extension, String mime, byte[] subtitle, String ip) {
        clear();
        String token = UUID.randomUUID().toString();
        String base = "http://" + ip + ":" + listener.getLocalPort();
        String videoPath = "/" + token + "/video." + extension;
        String subtitlePath = "/" + token + "/video.srt";
        Map<String, Resource> next = new HashMap<>();
        next.put(videoPath, new Resource(video, mime, subtitle == null ? null : base + subtitlePath));
        if (subtitle != null) {
            next.put(subtitlePath, new Resource(new Bytes(subtitle), "text/srt; charset=utf-8", null));
        }
        resources = next;
        return new String[]{base + videoPath, subtitle == null ? null : base + subtitlePath};
    }

    /** Deja de compartir y corta las descargas en curso. */
    void clear() {
        Map<String, Resource> old = resources;
        resources = Collections.emptyMap();
        for (Socket socket : open) quietClose(socket);
        for (Resource item : old.values()) quietClose(item.source);
    }

    private void serve(Socket socket) {
        open.add(socket);
        try {
            socket.setSoTimeout(15000);
            String request = readHead(socket.getInputStream());
            if (request != null) respond(socket.getOutputStream(), request);
        } catch (IOException e) {
            // Es normal: la TV corta la conexión cada vez que avanza o se detiene.
        } finally {
            open.remove(socket);
            quietClose(socket);
        }
    }

    private static String readHead(InputStream in) throws IOException {
        byte[] buffer = new byte[16384];
        int used = 0;
        while (used < buffer.length) {
            int count = in.read(buffer, used, buffer.length - used);
            if (count < 0) return null;
            used += count;
            String text = new String(buffer, 0, used, StandardCharsets.ISO_8859_1);
            int end = text.indexOf("\r\n\r\n");
            if (end >= 0) return text.substring(0, end);
        }
        return null;
    }

    private void respond(OutputStream out, String request) throws IOException {
        String[] lines = request.split("\r\n");
        String[] first = lines[0].split(" ");
        if (first.length < 2 || !(first[0].equals("GET") || first[0].equals("HEAD"))) {
            finish(out, "405 Method Not Allowed", "");
            return;
        }
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) headers.put(lines[i].substring(0, colon).toLowerCase(Locale.ROOT), lines[i].substring(colon + 1).trim());
        }
        String path = first[1];
        if (path.startsWith("http")) {
            try { path = URI.create(path).getPath(); } catch (IllegalArgumentException e) { path = ""; }
        }
        Resource resource = resources.get(path);
        if (resource == null) {
            Dlna.log.accept("Petición no encontrada");
            finish(out, "404 Not Found", "");
            return;
        }
        String range = headers.get("range");
        Dlna.log.accept("La TV pide " + first[0] + " " + path.substring(path.lastIndexOf('/') + 1) + " " + (range == null ? "completo" : range));

        long size = resource.source.size();
        long start = 0;
        long end = size - 1;
        String status = "200 OK";
        String extra = "";
        if (range != null) {
            long[] limits = parseRange(range, size);
            if (limits == null) {
                finish(out, "416 Range Not Satisfiable", "Content-Range: bytes */" + size + "\r\n");
                return;
            }
            start = limits[0];
            end = limits[1];
            status = "206 Partial Content";
            extra = "Content-Range: bytes " + start + "-" + end + "/" + size + "\r\n";
        }
        // Samsung pregunta por los subtítulos con esta cabecera propia.
        if (resource.caption != null) extra += "CaptionInfo.sec: " + resource.caption + "\r\n";
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + resource.mime + "\r\nContent-Length: " + (end - start + 1)
                + "\r\nAccept-Ranges: bytes\r\n" + extra + "transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: "
                + FEATURES + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        if (first[0].equals("HEAD")) return;
        byte[] buffer = new byte[131072];
        while (start <= end) {
            int count = resource.source.read(buffer, (int) Math.min(buffer.length, end - start + 1), start);
            if (count <= 0) break;
            out.write(buffer, 0, count);
            start += count;
        }
        out.flush();
    }

    private static void finish(OutputStream out, String status, String extra) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\n" + extra + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
    }

    static long[] parseRange(String header, long size) {
        if (size <= 0 || !header.toLowerCase(Locale.ROOT).startsWith("bytes=")) return null;
        String[] parts = header.substring(6).trim().split("-", -1);
        if (parts.length != 2) return null;
        try {
            if (parts[0].isEmpty()) {
                long last = Long.parseLong(parts[1]);
                return last > 0 ? new long[]{size - Math.min(last, size), size - 1} : null;
            }
            long start = Long.parseLong(parts[0]);
            long end = parts[1].isEmpty() ? size - 1 : Math.min(Long.parseLong(parts[1]), size - 1);
            return start < size && end >= start ? new long[]{start, end} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static void quietClose(Closeable item) {
        try { if (item != null) item.close(); } catch (IOException ignored) { }
    }

    // ---------- Tipos de archivo ----------

    static final Map<String, String[]> TYPES = new LinkedHashMap<>();
    static {
        TYPES.put("mp4", new String[]{"video/mp4"});
        TYPES.put("m4v", new String[]{"video/mp4", "video/x-m4v"});
        TYPES.put("3gp", new String[]{"video/3gpp"});
        TYPES.put("mov", new String[]{"video/quicktime", "video/mp4"});
        TYPES.put("mkv", new String[]{"video/x-mkv", "video/x-matroska"});
        TYPES.put("avi", new String[]{"video/x-msvideo", "video/avi", "video/x-avi", "video/x-divx"});
        TYPES.put("ts", new String[]{"video/vnd.dlna.mpeg-tts", "video/mp2t", "video/mpeg", "video/mp2ts"});
        TYPES.put("m2ts", TYPES.get("ts"));
        TYPES.put("mpg", new String[]{"video/mpeg"});
        TYPES.put("mpeg", new String[]{"video/mpeg"});
        TYPES.put("wmv", new String[]{"video/x-ms-wmv"});
    }

    /** Usa el nombre de tipo que la propia TV anuncia, si lo hay. */
    static String mime(String extension, Set<String> accepted) {
        String[] options = TYPES.get(extension);
        for (String option : options) if (accepted.contains(option)) return option;
        return options[0];
    }

    /** Extensión admitida según el nombre o, si no la tiene, según el tipo que indica Android. Null si no se admite. */
    static String extension(String name, String type) {
        String found = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (TYPES.containsKey(found)) return found;
        for (Map.Entry<String, String[]> entry : TYPES.entrySet()) {
            for (String option : entry.getValue()) if (option.equals(type)) return entry.getKey();
        }
        return null;
    }
}
