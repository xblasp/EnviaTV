package app.enviatv;

import java.io.File;
import java.io.FileInputStream;

/** Se ejecuta en un Android con app_process, sin instalar la app. Uso: entrada salida [porcentaje en que cancelar] */
public final class ProbarConversion {
    public static void main(String[] args) throws Exception {
        File out = new File(args[1]);
        int limit = args.length > 2 ? Integer.parseInt(args[2]) : 1000;
        long start = System.nanoTime();
        int[] last = {0};
        try (FileInputStream video = new FileInputStream(args[0]); FileInputStream audio = new FileInputStream(args[0])) {
            Converter.convert(video.getFD(), audio.getFD(), out, percent -> {
                if (percent < last[0]) throw new AssertionError("el progreso retrocede");
                last[0] = percent;
                return percent < limit;
            });
            System.out.println("CONVERTIDO " + out.length() + " bytes en " + (System.nanoTime() - start) / 1_000_000 + " ms, progreso " + last[0]);
        } catch (Converter.Cancelled e) {
            System.out.println("CANCELADO, archivo borrado: " + !out.exists());
        } catch (java.io.IOException e) {
            System.out.println("ERROR " + e.getMessage() + ", archivo borrado: " + !out.exists());
        }
        System.exit(0);
    }
}
