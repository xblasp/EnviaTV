package app.enviatv;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Estado y lógica de la app. Vive fuera de la pantalla para seguir enviando con el móvil bloqueado. */
final class Session {
    private static Session instance;

    static synchronized Session get(Context context) {
        if (instance == null) instance = new Session(context.getApplicationContext());
        return instance;
    }

    interface Order { void run(Dlna.Tv tv) throws Exception; }

    // Lo que muestra la pantalla. Solo se modifica en el hilo principal.
    List<Dlna.Tv> tvs = new ArrayList<>();
    Dlna.Tv selected;
    Uri video, subtitle;
    String videoName, subtitleName, warning;
    String status = "Busca tu TV para empezar.";
    boolean error, searching, busy, active, paused, convert;
    int position, duration, volume = -1;
    Runnable listener;

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService orders = Executors.newSingleThreadExecutor();
    private final ExecutorService background = Executors.newCachedThreadPool();
    private final MediaServer server = new MediaServer();
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private Dlna.Tv current;
    private volatile int generation;
    private final File converted;
    private Uri convertedFrom; // Solo se usa en la cola de envíos.

    private Session(Context context) {
        this.context = context;
        Dlna.log = this::log;
        converted = new File(context.getCacheDir(), "convertido.mp4");
        converted.delete();
    }

    // ---------- Registro ----------

    void log(String message) {
        synchronized (lines) {
            if (lines.size() >= 600) lines.removeFirst();
            lines.add(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()) + " " + message);
        }
    }

    String report() {
        synchronized (lines) {
            return "EnviaTV Android " + version() + " · Android " + android.os.Build.VERSION.RELEASE + " · "
                    + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + "\n" + String.join("\n", lines);
        }
    }

    private String version() {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    private void changed() { if (listener != null) listener.run(); }

    private void say(String message, boolean isError) {
        log(message);
        status = message;
        error = isError;
        changed();
    }

    private static String reason(Exception e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    // ---------- Búsqueda ----------

    void search(String typed) {
        if (searching) return;
        String ip = typed.trim().isEmpty() ? null : typed.trim();
        if (ip != null && !ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            say("Esa IP no es válida. Debe ser como 192.168.1.20.", true);
            return;
        }
        searching = true;
        say("Buscando televisores…", false);
        background.execute(() -> {
            List<Dlna.Tv> found = new ArrayList<>();
            String failure = null;
            WifiManager.MulticastLock lock = context.getSystemService(WifiManager.class).createMulticastLock("EnviaTV");
            try {
                lock.acquire();
                if (!useLocalNetwork()) failure = "Conecta el móvil al WiFi de la TV y vuelve a buscar.";
                else found = Dlna.search(ip, 5000);
            } catch (Exception e) {
                failure = "Error al buscar: " + reason(e);
            } finally {
                if (lock.isHeld()) lock.release();
            }
            List<Dlna.Tv> result = found;
            String problem = failure;
            main.post(() -> {
                searching = false;
                String previous = selected == null ? null : selected.id;
                tvs = result;
                selected = result.isEmpty() ? null : result.get(0);
                for (Dlna.Tv tv : result) if (tv.id.equals(previous)) selected = tv;
                if (problem != null) say(problem, true);
                else if (result.isEmpty()) say("No encontré ninguna TV. Comprueba que esté encendida y en el mismo WiFi que el móvil.", true);
                else say(result.size() == 1 ? "TV encontrada. Elige un video y pulsa Enviar." : "Encontré " + result.size() + " televisores. Elige uno.", false);
            });
        });
    }

    /** Si el WiFi no tiene internet, Android usaría los datos móviles y no llegaría a la TV. */
    @SuppressWarnings("deprecation")
    private boolean useLocalNetwork() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities info = manager.getNetworkCapabilities(network);
            if (info == null || info.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
            if (info.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || info.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                manager.bindProcessToNetwork(network);
                return true;
            }
        }
        manager.bindProcessToNetwork(null);
        return false;
    }

    // ---------- Selección ----------

    void choose(Uri uri) {
        String name = nameOf(uri, "video");
        if (MediaServer.extension(name, context.getContentResolver().getType(uri)) == null) {
            say("Formato no admitido: " + name, true);
            return;
        }
        video = uri;
        videoName = name;
        subtitle = null;
        subtitleName = null;
        warning = null;
        convert = false;
        changed();
        orders.execute(() -> { // Libera el espacio de la conversión anterior.
            if (!uri.equals(convertedFrom)) { converted.delete(); convertedFrom = null; }
        });
        background.execute(() -> {
            String found = problem(uri);
            main.post(() -> {
                if (!uri.equals(video)) return;
                warning = found;
                convert = found != null;
                changed();
            });
        });
    }

    void chooseSubtitle(Uri uri) {
        String name = uri == null ? null : nameOf(uri, "subtítulos");
        if (name != null && !name.toLowerCase(Locale.ROOT).endsWith(".srt")) {
            say("Los subtítulos deben ser un archivo .srt.", true);
            return;
        }
        subtitle = uri;
        subtitleName = name;
        changed();
    }

    private String nameOf(Uri uri, String fallback) {
        try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) return cursor.getString(0);
        } catch (RuntimeException e) {
            log("Sin nombre de archivo: " + e);
        }
        return fallback;
    }

    /** Muchos móviles graban en HEVC o en 4K, que los televisores antiguos no leen. */
    private String problem(Uri uri) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String type = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                log("Pista " + i + ": " + type);
                String name = "video/hevc".equals(type) ? "HEVC (H.265)" : "video/av01".equals(type) ? "AV1"
                        : "video/x-vnd.on2.vp9".equals(type) ? "VP9" : "video/dolby-vision".equals(type) ? "Dolby Vision" : null;
                if (name != null) return "Este video usa " + name + ". Un televisor antiguo puede no reproducirlo.";
                if (type != null && type.startsWith("video/")) {
                    int width = Converter.number(extractor.getTrackFormat(i), MediaFormat.KEY_WIDTH);
                    int height = Converter.number(extractor.getTrackFormat(i), MediaFormat.KEY_HEIGHT);
                    if (Math.max(width, height) > 1920 || Math.min(width, height) > 1088) {
                        return "Este video es de " + width + "×" + height + ". Un televisor Full HD puede no reproducirlo.";
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            log("No se pudo analizar el video: " + e);
        } finally {
            extractor.release();
        }
        return null;
    }

    // ---------- Envío ----------

    /** Lo llama CastService cuando ya está en primer plano. */
    void begin() {
        Dlna.Tv tv = selected;
        Uri file = video;
        Uri captions = subtitle;
        if (tv == null || file == null || busy) {
            if (!busy && !active) stopService();
            return;
        }
        String name = videoName;
        boolean change = convert;
        int mine = ++generation;
        busy = true;
        active = false;
        String sending = "Enviando a " + tv.name + "… Si la TV pide permiso, acéptalo con el control remoto.";
        say(change ? "Preparando la conversión…" : sending, false);
        orders.execute(() -> {
            try {
                ContentResolver resolver = context.getContentResolver();
                if (change) {
                    convert(resolver, file, mine);
                    main.post(() -> { if (mine == generation) say(sending, false); });
                }
                useLocalNetwork();
                server.start();
                String extension = change ? "mp4" : MediaServer.extension(name, resolver.getType(file));
                byte[] text = null;
                if (captions != null) {
                    try (InputStream in = resolver.openInputStream(captions)) { text = Dlna.readAll(in, 5_000_000); }
                }
                String mime = MediaServer.mime(extension, Dlna.acceptedTypes(tv));
                String ip = Dlna.localIp(tv.host);
                if (mine != generation) throw new Converter.Cancelled();
                FileSource source = new FileSource(change
                        ? ParcelFileDescriptor.open(converted, ParcelFileDescriptor.MODE_READ_ONLY)
                        : resolver.openFileDescriptor(file, "r"));
                log("Enviando ." + extension + " como " + mime + ", " + source.size() / 1_048_576 + " MB, subtítulos: " + (text == null ? "no" : "sí"));
                String[] links = server.publish(source, extension, mime, text, ip);
                int dot = name.lastIndexOf('.');
                Dlna.load(tv, links[0], dot > 0 ? name.substring(0, dot) : name, mime, source.size(), links[1]);
                Dlna.play(tv);
                int level = Dlna.volume(tv);
                main.post(() -> {
                    busy = false;
                    if (mine != generation) { // Se canceló mientras la TV cargaba el video.
                        orders.execute(() -> {
                            try { Dlna.stop(tv); } catch (IOException e) { log("Al cancelar: " + reason(e)); }
                        });
                        changed();
                        return;
                    }
                    current = tv;
                    active = true;
                    paused = false;
                    position = duration = 0;
                    volume = level;
                    say("Reproduciendo en " + tv.name + ".", false);
                    background.execute(() -> watch(tv, mine));
                });
            } catch (Exception e) {
                main.post(() -> {
                    busy = false;
                    if (mine == generation) end(reason(e), true);
                    else changed();
                });
            }
        });
    }

    /** Deja el video convertido en la memoria temporal. Si ya lo estaba, no repite el trabajo. */
    private void convert(ContentResolver resolver, Uri uri, int mine) throws Exception {
        if (uri.equals(convertedFrom) && converted.exists()) return;
        convertedFrom = null;
        long start = System.nanoTime();
        int[] shown = {-1};
        try (ParcelFileDescriptor video = resolver.openFileDescriptor(uri, "r");
             ParcelFileDescriptor audio = resolver.openFileDescriptor(uri, "r")) {
            if (video == null || audio == null) throw new IOException("No se pudo abrir el video.");
            if (video.getStatSize() <= 0) throw new IOException("Este video está en la nube. Descárgalo al móvil y vuelve a elegirlo.");
            Converter.convert(video.getFileDescriptor(), audio.getFileDescriptor(), converted, percent -> {
                if (percent != shown[0]) {
                    shown[0] = percent;
                    main.post(() -> {
                        if (mine != generation) return;
                        status = "Convirtiendo el video para la TV: " + percent + " %";
                        error = false;
                        changed();
                    });
                }
                return mine == generation;
            });
        }
        convertedFrom = uri;
        log("Convertido en " + (System.nanoTime() - start) / 1_000_000_000 + " s, " + converted.length() / 1_048_576 + " MB");
    }

    private void watch(Dlna.Tv tv, int mine) {
        boolean started = false;
        int idle = 0;
        int failures = 0;
        while (mine == generation) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            try {
                String state = Dlna.state(tv);
                int[] place = Dlna.position(tv);
                failures = 0;
                boolean isPaused = state.equals("PAUSED_PLAYBACK");
                if (state.equals("PLAYING") || isPaused) { started = true; idle = 0; }
                if (state.equals("STOPPED") || state.equals("NO_MEDIA_PRESENT")) idle++;
                if (idle >= (started ? 2 : 15)) {
                    finish(mine, started ? "La reproducción terminó."
                            : "La TV no llegó a reproducir el video. Puede que no admita su formato.", !started);
                    return;
                }
                main.post(() -> {
                    if (mine != generation) return;
                    position = place[0];
                    duration = place[1];
                    paused = isPaused;
                    changed();
                });
            } catch (IOException e) {
                if (++failures >= 10) {
                    finish(mine, "Se perdió la conexión con la TV.", true);
                    return;
                }
            }
        }
    }

    private void finish(int mine, String message, boolean isError) {
        main.post(() -> { if (mine == generation) end(message, isError); });
    }

    private void end(String message, boolean isError) {
        generation++;
        active = false;
        paused = false;
        current = null;
        // En la misma cola que los envíos: así nunca borra un video enviado después.
        orders.execute(server::clear);
        stopService();
        say(message, isError);
    }

    private void stopService() { context.stopService(new Intent(context, CastService.class)); }

    void stop() {
        Dlna.Tv tv = current;
        if (busy) {
            end("Cancelado.", false);
            return;
        }
        if (tv == null) {
            stopService();
            return;
        }
        end("Detenido.", false);
        orders.execute(() -> {
            try { Dlna.stop(tv); } catch (IOException e) { log("Al detener: " + reason(e)); }
        });
    }

    private void order(Order work) {
        Dlna.Tv tv = current;
        if (tv == null) return;
        orders.execute(() -> {
            try { work.run(tv); } catch (Exception e) { main.post(() -> say(reason(e), true)); }
        });
    }

    void togglePause() {
        boolean wasPaused = paused;
        paused = !paused;
        changed();
        order(tv -> { if (wasPaused) Dlna.play(tv); else Dlna.pause(tv); });
    }

    void seek(int target) {
        int value = Math.max(0, duration > 0 ? Math.min(target, duration) : target);
        position = value;
        changed();
        order(tv -> Dlna.seek(tv, value));
    }

    void setVolume(int value) {
        volume = value;
        order(tv -> Dlna.setVolume(tv, value));
    }

    /** Mantiene el archivo abierto, así se sigue leyendo aunque se cierre la pantalla. */
    private static final class FileSource implements MediaServer.Source {
        private final ParcelFileDescriptor file;
        private final FileChannel channel;
        private final long size;

        FileSource(ParcelFileDescriptor file) throws IOException {
            if (file == null) throw new IOException("No se pudo abrir el video.");
            this.file = file;
            size = file.getStatSize();
            if (size <= 0) {
                file.close();
                throw new IOException("Este video está en la nube. Descárgalo al móvil y vuelve a elegirlo.");
            }
            channel = new FileInputStream(file.getFileDescriptor()).getChannel();
        }

        public long size() { return size; }

        public int read(byte[] buffer, int length, long position) throws IOException {
            return channel.read(ByteBuffer.wrap(buffer, 0, length), position);
        }

        public void close() throws IOException {
            channel.close();
            file.close();
        }
    }
}
