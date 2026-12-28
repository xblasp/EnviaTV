package app.enviatv;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;

/** Ejecuta en la Mac el mismo código de red de la app Android. Uso: --probar IP video [subtitulos.srt] */
final class Probar {
    public static void main(String[] args) throws Exception {
        Dlna.log = System.out::println;
        Dlna.Tv tv = Dlna.search(args[1], 2000).get(0);
        File file = new File(args[2]);
        RandomAccessFile data = new RandomAccessFile(file, "r");
        MediaServer.Source source = new MediaServer.Source() {
            public long size() { return file.length(); }
            public synchronized int read(byte[] buffer, int length, long position) throws IOException {
                data.seek(position);
                return data.read(buffer, 0, length);
            }
            public void close() throws IOException { data.close(); }
        };
        MediaServer server = new MediaServer();
        server.start();
        String extension = MediaServer.extension(file.getName(), null);
        String mime = MediaServer.mime(extension, Dlna.acceptedTypes(tv));
        byte[] subtitle = args.length > 3 ? Files.readAllBytes(new File(args[3]).toPath()) : null;
        String[] links = server.publish(source, extension, mime, subtitle, Dlna.localIp(tv.host));
        String title = file.getName().substring(0, file.getName().lastIndexOf('.'));
        Dlna.load(tv, links[0], title, mime, file.length(), links[1]);
        Dlna.play(tv);
        int[] place = Dlna.position(tv);
        verify(Dlna.state(tv).equals("PLAYING") && place[0] == 3 && place[1] == 5400, "estado y posición");
        Dlna.seek(tv, 65);
        Dlna.pause(tv);
        verify(Dlna.state(tv).equals("PAUSED_PLAYBACK"), "pausa");
        Dlna.setVolume(tv, Dlna.volume(tv));
        Dlna.stop(tv);
        server.clear();
        verify("mp4".equals(MediaServer.extension("compartido", "video/mp4")), "tipo sin extensión");
        verify("mkv".equals(MediaServer.extension("a", "video/x-matroska")), "tipo mkv");
        verify(MediaServer.extension("foto.jpg", "image/jpeg") == null, "formato no admitido");
        System.out.println("PRUEBA CORRECTA");
        System.exit(0);
    }

    private static void verify(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }
}
