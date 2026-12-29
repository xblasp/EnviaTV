# EnviaTV

App gratuita para Mac y Android que envía videos a un televisor por la red de casa, usando el estándar UPnP/DLNA. No hay que instalar nada en la TV.

> **Estado:** la app de Mac funciona con un televisor real (Samsung UN55F7500). La de Android es nueva: se probó en una tablet Huawei con una TV simulada y falta confirmarla con un televisor real. Son versiones independientes: 0.1.0 para Mac y 0.3.0 para Android.

## Requisitos

- Mac con macOS 13 Ventura o posterior (Intel o Apple Silicon), o un móvil con Android 8 o posterior.
- TV compatible con DLNA, encendida y en la misma red.

## Android

1. En el móvil, descarga [EnviaTV.apk (versión 0.3.0)](https://github.com/xblasp/EnviaTV/releases/download/v0.3.0/EnviaTV.apk) y ábrelo.
2. Android pedirá permitir la instalación desde el navegador, y puede avisar de que no conoce la app, porque no viene de Google Play.
3. Conecta el móvil al WiFi de la TV, abre EnviaTV, elige la TV y el video, y pulsa **Enviar a la TV**.

También puedes abrir un video en la galería y usar **Compartir > EnviaTV**. Los subtítulos `.srt` se eligen a mano. El envío sigue con la pantalla apagada y se detiene desde la notificación.

Muchos móviles graban en HEVC (H.265) o en 4K, que los televisores antiguos no leen. La app lo detecta y convierte el video a H.264 en Full HD antes de enviarlo, sin tocar el original. Suele tardar más o menos lo que dura el video. Si tu TV es moderna, desmarca **Convertirlo antes de enviar**.

La conversión necesita espacio libre (unos 75 MB por minuto) y solo admite videos con audio AAC, que es el que usan casi todos los móviles al grabar.

## Instalar en Mac

1. Descarga [EnviaTV.zip (versión 0.1.0)](https://github.com/xblasp/EnviaTV/releases/download/v0.1.0/EnviaTV.zip) y ábrelo.
2. Mueve `EnviaTV` a **Aplicaciones**.
3. La primera vez, haz **clic derecho sobre la app > Abrir > Abrir**. macOS avisa porque la app no está firmada con una cuenta de desarrollador de Apple. Si no te deja, ve a **Ajustes del Sistema > Privacidad y seguridad** y pulsa **Abrir igualmente**.
4. Si macOS pregunta por conexiones entrantes o por la red local, pulsa **Permitir**. Sin eso la TV no puede leer el video.

## Usar

1. Pulsa **Buscar** y elige tu TV.
2. Elige un video o arrástralo a la ventana. Si hay un `.srt` con el mismo nombre en la misma carpeta, se carga solo.
3. Pulsa **Enviar a la TV**. La TV puede pedir permiso la primera vez: acéptalo con el control remoto.

No cierres la app ni la Mac mientras ves el video.

## Si algo falla

- **No aparece la TV:** comprueba que ambas estén en la misma red, sin VPN ni red de invitados. También puedes escribir la IP de la TV, que está en su menú de red.
- **La TV no reproduce el video:** puede que no admita ese formato. Prueba con un MP4 en H.264.
- **Para pedir ayuda:** pulsa **Copiar diagnóstico** y pega el texto en un mensaje. Incluye datos de tu red local, como la IP y el nombre de la TV, así que envíalo en privado.

## Límites de esta versión

- Envía archivos de video, no la pantalla de la Mac.
- La app de Mac no convierte formatos: la TV debe admitir el archivo. Los televisores de 2013 no suelen leer HEVC/H.265.
- No sirve para Netflix ni otros servicios con protección anticopia.

## Compilar

Con Xcode instalado:

```bash
./build.sh
```

Para Android, con el SDK de Android y un JDK:

```bash
./android/build.sh
```

Para probar la app de Mac contra la TV simulada:

```bash
mkdir -p build/prueba && python3 tests/tv_simulada.py build/EnviaTV.app/Contents/MacOS/EnviaTV build/prueba
```
