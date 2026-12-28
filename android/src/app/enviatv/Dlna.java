package app.enviatv;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** Búsqueda de televisores y órdenes UPnP/DLNA. No depende de Android, para poder probarlo en la Mac. */
final class Dlna {
    static volatile Consumer<String> log = message -> { };

    static final class Tv {
        String id, name, model, host;
        URL avTransport, renderingControl, connectionManager;

        @Override public String toString() { return name; }
    }

    static final class Rejected extends IOException {
        Rejected(String message) { super(message); }
    }

    // ---------- Búsqueda (SSDP) ----------

    /** Busca televisores. Si se indica una IP, pregunta solo a ese equipo. */
    static List<Tv> search(String ip, int millis) throws Exception {
        Set<URL> locations = ssdp(ip, millis);
        log.accept("SSDP: " + locations.size() + " descripciones encontradas");
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Future<Tv>> pending = new ArrayList<>();
            for (URL url : locations) pending.add(pool.submit(() -> describe(url)));
            Map<String, Tv> found = new LinkedHashMap<>();
            for (Future<Tv> item : pending) {
                try {
                    Tv tv = item.get();
                    if (tv != null) found.put(tv.id, tv);
                } catch (java.util.concurrent.ExecutionException e) {
                    log.accept("No se pudo leer un equipo: " + e.getCause());
                }
            }
            return new ArrayList<>(found.values());
        } finally {
            pool.shutdownNow();
        }
    }

    private static Set<URL> ssdp(String ip, int millis) throws IOException {
        InetAddress target = InetAddress.getByName(ip == null ? "239.255.255.250" : ip);
        List<DatagramSocket> sockets = new ArrayList<>();
        Set<URL> locations = new LinkedHashSet<>();
        try {
            if (ip != null) {
                sockets.add(new DatagramSocket());
            } else {
                for (NetworkInterface item : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    if (!item.isUp() || item.isLoopback() || !item.supportsMulticast()) continue;
                    for (InterfaceAddress address : item.getInterfaceAddresses()) {
                        if (!(address.getAddress() instanceof Inet4Address)) continue;
                        try {
                            MulticastSocket socket = new MulticastSocket();
                            sockets.add(socket);
                            socket.setNetworkInterface(item);
                            socket.setTimeToLive(2);
                            log.accept("Buscando desde " + address.getAddress().getHostAddress() + " (" + item.getName() + ")");
                        } catch (IOException e) {
                            log.accept("Red no disponible " + item.getName() + ": " + e.getMessage());
                        }
                        break;
                    }
                }
            }
            for (DatagramSocket socket : sockets) socket.setSoTimeout(100);
            String[] types = {"urn:schemas-upnp-org:device:MediaRenderer:1",
                    "urn:schemas-upnp-org:service:AVTransport:1", "ssdp:all"};
            long start = System.nanoTime();
            int rounds = 0;
            byte[] buffer = new byte[8192];
            while (!sockets.isEmpty()) {
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                if (elapsed >= millis) break;
                // UDP puede perder paquetes: se repite la pregunta tres veces.
                if (rounds < 3 && elapsed >= rounds * 1000L) {
                    rounds++;
                    for (DatagramSocket socket : sockets) {
                        for (String type : types) {
                            byte[] ask = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: "
                                    + type + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
                            try {
                                socket.send(new DatagramPacket(ask, ask.length, target, 1900));
                            } catch (IOException e) {
                                log.accept("Error al buscar: " + e.getMessage());
                            }
                        }
                    }
                }
                for (DatagramSocket socket : sockets) {
                    try {
                        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                        socket.receive(packet);
                        URL url = location(new String(buffer, 0, packet.getLength(), StandardCharsets.UTF_8));
                        // Solo se acepta una descripción alojada en el mismo equipo que respondió.
                        if (url != null && url.getHost().equals(packet.getAddress().getHostAddress())
                                && locations.size() < 64) addOnce(locations, url);
                    } catch (SocketTimeoutException ignored) {
                    } catch (IOException e) {
                        log.accept("Error al escuchar: " + e.getMessage());
                    }
                }
            }
        } finally {
            for (DatagramSocket socket : sockets) socket.close();
        }
        return locations;
    }

    private static void addOnce(Set<URL> set, URL url) {
        for (URL item : set) if (item.toString().equals(url.toString())) return;
        set.add(url);
    }

    private static URL location(String reply) {
        for (String line : reply.split("\r\n")) {
            if (!line.toLowerCase(Locale.ROOT).startsWith("location:")) continue;
            try {
                URL url = new URL(line.substring(9).trim());
                return url.getProtocol().equals("http") ? url : null;
            } catch (IOException e) {
                return null;
            }
        }
        return null;
    }

    /** Lee la descripción de un equipo. Devuelve null si no es un reproductor. */
    private static Tv describe(URL url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(4000);
        connection.setInstanceFollowRedirects(false);
        Document doc;
        try (InputStream in = connection.getInputStream()) {
            doc = parse(readAll(in, 1_000_000));
        } finally {
            connection.disconnect();
        }
        Tv tv = new Tv();
        tv.host = url.getHost();
        tv.name = first(doc, "friendlyName");
        tv.model = first(doc, "manufacturer") + " " + first(doc, "modelName");
        tv.id = first(doc, "UDN");
        if (tv.id.isEmpty()) tv.id = url.toString();
        if (tv.name.isEmpty()) tv.name = tv.host;
        NodeList services = doc.getElementsByTagNameNS("*", "service");
        for (int i = 0; i < services.getLength(); i++) {
            Element service = (Element) services.item(i);
            String type = child(service, "serviceType");
            String control = child(service, "controlURL");
            if (control.isEmpty()) continue;
            if (type.contains(":AVTransport:")) tv.avTransport = new URL(url, control);
            if (type.contains(":RenderingControl:")) tv.renderingControl = new URL(url, control);
            if (type.contains(":ConnectionManager:")) tv.connectionManager = new URL(url, control);
        }
        if (tv.avTransport == null) {
            log.accept("Equipo sin reproductor DLNA: " + tv.name + " [" + tv.model + "]");
            return null;
        }
        log.accept("TV encontrada: " + tv.name + " [" + tv.model + "] " + url);
        return tv;
    }

    /** IP de este equipo vista desde la TV: es la que se pone en la dirección del video. */
    static String localIp(String host) throws IOException {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(InetAddress.getByName(host), 1900);
            InetAddress address = socket.getLocalAddress();
            if (address.isAnyLocalAddress()) throw new IOException("El móvil no tiene conexión con la TV.");
            return address.getHostAddress();
        }
    }

    // ---------- Órdenes (SOAP) ----------

    private static Map<String, String> call(URL url, String service, String action, String... args) throws IOException {
        String type = "urn:schemas-upnp-org:service:" + service + ":1";
        StringBuilder inner = new StringBuilder();
        for (int i = 0; i < args.length; i += 2) {
            inner.append('<').append(args[i]).append('>').append(escape(args[i + 1])).append("</").append(args[i]).append('>');
        }
        byte[] body = ("<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:"
                + action + " xmlns:u=\"" + type + "\">" + inner + "</u:" + action + "></s:Body></s:Envelope>")
                .getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(10000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            connection.setRequestProperty("SOAPACTION", "\"" + type + "#" + action + "\"");
            connection.getOutputStream().write(body);
            int status = connection.getResponseCode();
            Map<String, String> values = new HashMap<>();
            try (InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
                if (in != null) collect(parse(readAll(in, 1_000_000)).getDocumentElement(), values);
            } catch (Exception e) {
                if (status == 200) log.accept(action + ": respuesta ilegible");
            }
            if (status != 200) {
                String code = values.containsKey("errorCode") ? values.get("errorCode") : "HTTP " + status;
                String detail = values.containsKey("errorDescription") ? values.get("errorDescription") : "";
                log.accept(action + " rechazado: " + code + " " + detail);
                throw new Rejected("La TV rechazó la orden " + action + " (" + code + " " + detail + ")");
            }
            return values;
        } finally {
            connection.disconnect();
        }
    }

    private static Map<String, String> av(Tv tv, String action, String... extra) throws IOException {
        String[] args = new String[extra.length + 2];
        args[0] = "InstanceID";
        args[1] = "0";
        System.arraycopy(extra, 0, args, 2, extra.length);
        return call(tv.avTransport, "AVTransport", action, args);
    }

    /** Tipos de archivo que la TV dice aceptar. */
    static Set<String> acceptedTypes(Tv tv) {
        Set<String> types = new LinkedHashSet<>();
        if (tv.connectionManager == null) return types;
        try {
            String sink = call(tv.connectionManager, "ConnectionManager", "GetProtocolInfo").get("Sink");
            for (String entry : (sink == null ? "" : sink).split(",")) {
                String[] parts = entry.split(":");
                if (parts.length >= 3) types.add(parts[2].toLowerCase(Locale.ROOT));
            }
            log.accept("Formatos que acepta la TV: " + types);
        } catch (IOException e) {
            log.accept("La TV no informó sus formatos: " + e.getMessage());
        }
        return types;
    }

    static void load(Tv tv, String video, String title, String mime, long size, String subtitle) throws IOException {
        try { stop(tv); } catch (Rejected ignored) { }
        String extra = "";
        if (subtitle != null) {
            String url = escape(subtitle);
            extra = "<sec:CaptionInfoEx sec:type=\"srt\">" + url + "</sec:CaptionInfoEx><sec:CaptionInfo sec:type=\"srt\">" + url
                    + "</sec:CaptionInfo><res protocolInfo=\"http-get:*:text/srt:*\">" + url + "</res>";
        }
        String metadata = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" xmlns:sec=\"http://www.sec.co.kr/\"><item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>"
                + escape(title) + "</dc:title><upnp:class>object.item.videoItem.movie</upnp:class><res protocolInfo=\"http-get:*:"
                + mime + ":" + MediaServer.FEATURES + "\" size=\"" + size + "\">" + escape(video) + "</res>" + extra + "</item></DIDL-Lite>";
        av(tv, "SetAVTransportURI", "CurrentURI", video, "CurrentURIMetaData", metadata);
    }

    /** Algunas TV tardan un momento en aceptar Play tras cargar el video. */
    static void play(Tv tv) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                av(tv, "Play", "Speed", "1");
                return;
            } catch (Rejected e) {
                if (attempt >= 5) throw e;
                Thread.sleep(600);
            }
        }
    }

    static void pause(Tv tv) throws IOException { av(tv, "Pause"); }
    static void stop(Tv tv) throws IOException { av(tv, "Stop"); }

    static void seek(Tv tv, int seconds) throws IOException {
        av(tv, "Seek", "Unit", "REL_TIME", "Target", formatTime(seconds));
    }

    static String state(Tv tv) throws IOException {
        String value = av(tv, "GetTransportInfo").get("CurrentTransportState");
        return value == null ? "" : value;
    }

    /** Devuelve {posición, duración} en segundos. */
    static int[] position(Tv tv) throws IOException {
        Map<String, String> info = av(tv, "GetPositionInfo");
        return new int[]{parseTime(info.get("RelTime")), parseTime(info.get("TrackDuration"))};
    }

    /** Volumen de 0 a 100, o -1 si la TV no lo permite. */
    static int volume(Tv tv) {
        if (tv.renderingControl == null) return -1;
        try {
            return Integer.parseInt(call(tv.renderingControl, "RenderingControl", "GetVolume",
                    "InstanceID", "0", "Channel", "Master").get("CurrentVolume"));
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }

    static void setVolume(Tv tv, int value) throws IOException {
        call(tv.renderingControl, "RenderingControl", "SetVolume",
                "InstanceID", "0", "Channel", "Master", "DesiredVolume", String.valueOf(value));
    }

    // ---------- Utilidades ----------

    static String escape(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC)
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String formatTime(int seconds) {
        int total = Math.max(0, seconds);
        return String.format(Locale.ROOT, "%02d:%02d:%02d", total / 3600, total / 60 % 60, total % 60);
    }

    static int parseTime(String text) {
        if (text == null) return 0;
        String[] parts = text.trim().split(":");
        if (parts.length != 3) return 0;
        try {
            return Integer.parseInt(parts[0]) * 3600 + Integer.parseInt(parts[1]) * 60 + (int) Double.parseDouble(parts[2]);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        for (int count; (count = in.read(buffer)) > 0; ) {
            out.write(buffer, 0, count);
            if (out.size() > limit) throw new IOException("Archivo demasiado grande");
        }
        return out.toByteArray();
    }

    private static Document parse(byte[] data) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setExpandEntityReferences(false);
        javax.xml.parsers.DocumentBuilder builder = factory.newDocumentBuilder();
        // Nunca se leen archivos ni direcciones citados dentro del XML.
        builder.setEntityResolver((id, system) -> new org.xml.sax.InputSource(new java.io.StringReader("")));
        return builder.parse(new ByteArrayInputStream(data));
    }

    private static String first(Document doc, String tag) {
        NodeList nodes = doc.getElementsByTagNameNS("*", tag);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim();
    }

    private static String child(Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagNameNS("*", tag);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim();
    }

    private static void collect(Element element, Map<String, String> values) {
        boolean leaf = true;
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element) {
                leaf = false;
                collect((Element) node, values);
            }
        }
        if (leaf) values.put(element.getLocalName(), element.getTextContent());
    }

    private Dlna() { }
}
