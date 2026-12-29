package app.enviatv;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Convierte cualquier video que el móvil sepa leer a MP4 H.264 de 1080p como máximo, con el chip de video. */
final class Converter {
    interface Progress {
        /** Devuelve false para cancelar. */
        boolean update(int percent);
    }

    static final class Cancelled extends IOException { }

    private static final long MAX_BYTES = 3_800_000_000L; // El MP4 de Android puede fallar por encima de 4 GB.
    private static final long STALL_NANOS = 20_000_000_000L;

    /** Los dos descriptores deben ser aperturas distintas del mismo archivo. */
    static void convert(FileDescriptor videoFile, FileDescriptor audioFile, File out, Progress progress) throws Exception {
        MediaExtractor video = new MediaExtractor();
        MediaExtractor audio = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        Surface input = null;
        Painter painter = null;
        boolean muxing = false;
        boolean complete = false;
        try {
            video.setDataSource(videoFile);
            audio.setDataSource(audioFile);
            MediaFormat source = select(video, "video/");
            if (source == null) throw new IOException("El archivo no contiene video.");
            MediaFormat sound = select(audio, "audio/");
            if (sound != null && !MediaFormat.MIMETYPE_AUDIO_AAC.equals(sound.getString(MediaFormat.KEY_MIME))) {
                throw new IOException("No puedo convertir este video: su audio usa " + sound.getString(MediaFormat.KEY_MIME)
                        + ". Desmarca la conversión para enviarlo tal cual.");
            }
            int width = source.getInteger(MediaFormat.KEY_WIDTH);
            int height = source.getInteger(MediaFormat.KEY_HEIGHT);
            int rotation = number(source, MediaFormat.KEY_ROTATION);
            long duration = source.containsKey(MediaFormat.KEY_DURATION) ? source.getLong(MediaFormat.KEY_DURATION) : 0;

            // Tamaños estándar y con franjas negras si hace falta: es lo que mejor aceptan las TV antiguas.
            boolean large = Math.max(width, height) > 1280;
            int outWidth = large ? 1920 : 1280;
            int outHeight = large ? 1080 : 720;
            int bitrate = bitrate(large, duration);
            long needed = (bitrate + 320_000L) / 8 * (duration / 1_000_000 + 1);
            if (out.getParentFile().getUsableSpace() < needed + 200_000_000L) {
                throw new IOException("No hay espacio para convertir el video. Libera unos " + (needed / 1_000_000 + 200) + " MB.");
            }

            MediaFormat target = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight);
            target.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            target.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            target.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            target.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            // El estándar de color de la TV en alta definición. Sin esto los colores salen algo cambiados.
            target.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            target.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            target.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(target, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            input = encoder.createInputSurface();
            encoder.start();

            boolean sideways = rotation % 180 != 0;
            painter = new Painter(input, outWidth, outHeight, sideways ? height : width, sideways ? width : height, rotation);
            // El giro lo aplica Painter; si no se quita aquí, se aplicaría dos veces.
            source.setInteger(MediaFormat.KEY_ROTATION, 0);
            if (Build.VERSION.SDK_INT >= 31) {
                source.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            }
            decoder = decoder(source);
            decoder.configure(source, painter.surface, null, 0);
            decoder.start();

            out.delete();
            muxer = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo soundInfo = new MediaCodec.BufferInfo();
            ByteBuffer packet = ByteBuffer.allocateDirect(1 << 20);
            int videoTrack = -1;
            int soundTrack = -1;
            boolean read = false;
            boolean decoded = false;
            boolean encoded = false;
            long previous = Long.MIN_VALUE / 2;
            long moved = System.nanoTime();

            while (!encoded) {
                if (!progress.update(duration > 0 && previous > 0 ? (int) Math.min(99, previous * 100 / duration) : 0)) throw new Cancelled();
                if (System.nanoTime() - moved > STALL_NANOS) throw new IOException("La conversión se detuvo. Este móvil no pudo procesar el video.");

                if (!read) {
                    int index = decoder.dequeueInputBuffer(0);
                    if (index >= 0) {
                        int size = video.readSampleData(decoder.getInputBuffer(index), 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            read = true;
                        } else {
                            decoder.queueInputBuffer(index, 0, size, video.getSampleTime(), 0);
                            video.advance();
                        }
                        moved = System.nanoTime();
                    }
                }

                if (!decoded) {
                    int index = decoder.dequeueOutputBuffer(info, 5000);
                    if (index >= 0) {
                        decoded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        // De 60 imágenes por segundo pasa a 30: tarda la mitad y la TV lo acepta mejor.
                        boolean use = info.size > 0 && info.presentationTimeUs >= previous + 30_000;
                        decoder.releaseOutputBuffer(index, use);
                        if (use) {
                            previous = info.presentationTimeUs;
                            painter.draw(previous);
                        }
                        if (decoded) encoder.signalEndOfInputStream();
                        moved = System.nanoTime();
                    }
                }

                for (int index; !encoded && (index = encoder.dequeueOutputBuffer(info, decoded ? 5000 : 0)) != MediaCodec.INFO_TRY_AGAIN_LATER; ) {
                    moved = System.nanoTime();
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        videoTrack = muxer.addTrack(encoder.getOutputFormat());
                        if (sound != null) soundTrack = muxer.addTrack(sound);
                        muxer.start();
                        muxing = true;
                    } else if (index >= 0) {
                        boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        encoded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (info.size > 0 && !config) {
                            if (sound != null) copySound(audio, muxer, soundTrack, packet, soundInfo, info.presentationTimeUs);
                            muxer.writeSampleData(videoTrack, encoder.getOutputBuffer(index), info);
                        }
                        encoder.releaseOutputBuffer(index, false);
                    }
                }
            }
            if (!muxing) throw new IOException("El video está vacío o dañado.");
            if (sound != null) copySound(audio, muxer, soundTrack, packet, soundInfo, Long.MAX_VALUE);
            muxer.stop();
            muxing = false;
            complete = true;
        } catch (MediaCodec.CodecException e) {
            throw new IOException("Este móvil no pudo convertir el video (" + e.getDiagnosticInfo() + ").", e);
        } finally {
            if (decoder != null) decoder.release();
            if (painter != null) painter.release();
            if (encoder != null) encoder.release();
            if (input != null) input.release();
            if (muxer != null) {
                try { if (muxing) muxer.stop(); } catch (RuntimeException ignored) { }
                muxer.release();
            }
            video.release();
            audio.release();
            if (!complete) out.delete();
        }
    }

    static int bitrate(boolean large, long durationUs) {
        long wanted = large ? 10_000_000 : 5_000_000;
        long seconds = durationUs / 1_000_000 + 1;
        return (int) Math.max(1_000_000, Math.min(wanted, MAX_BYTES * 8 / seconds - 320_000));
    }

    private static MediaFormat select(MediaExtractor extractor, String kind) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String type = format.getString(MediaFormat.KEY_MIME);
            if (type != null && type.startsWith(kind)) {
                extractor.selectTrack(i);
                return format;
            }
        }
        return null;
    }

    static int number(MediaFormat format, String key) {
        return format.containsKey(key) ? format.getInteger(key) : 0;
    }

    private static MediaCodec decoder(MediaFormat format) throws IOException {
        String type = format.getString(MediaFormat.KEY_MIME);
        try {
            return MediaCodec.createDecoderByType(type);
        } catch (IOException | IllegalArgumentException e) {
            if (!"video/dolby-vision".equals(type)) throw new IOException("Este móvil no sabe leer videos " + type + ".", e);
            // La capa base de Dolby Vision en móviles es HEVC normal.
            format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC);
            return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC);
        }
    }

    /** Copia el audio sin tocarlo, al ritmo del video. */
    private static void copySound(MediaExtractor audio, MediaMuxer muxer, int track, ByteBuffer packet,
                                  MediaCodec.BufferInfo info, long until) {
        while (audio.getSampleTime() >= 0 && audio.getSampleTime() <= until) {
            int size = audio.readSampleData(packet, 0);
            if (size < 0) return;
            info.set(0, size, audio.getSampleTime(), MediaCodec.BUFFER_FLAG_KEY_FRAME);
            muxer.writeSampleData(track, packet, info);
            audio.advance();
        }
    }

    /** Dibuja cada imagen del video, girada y a escala, en la entrada del codificador. */
    private static final class Painter {
        final Surface surface;
        private final SurfaceTexture texture;
        private final HandlerThread thread = new HandlerThread("imagenes");
        private final Object lock = new Object();
        private final EGLDisplay display;
        private final EGLContext context;
        private final EGLSurface window;
        private final int program;
        private final int x, y, width, height;
        private final float[] position = new float[16];
        private final float[] crop = new float[16];
        private final FloatBuffer corners;
        private boolean ready;

        Painter(Surface output, int outWidth, int outHeight, int shownWidth, int shownHeight, int rotation) throws IOException {
            float scale = Math.min((float) outWidth / shownWidth, (float) outHeight / shownHeight);
            width = Math.round(shownWidth * scale);
            height = Math.round(shownHeight * scale);
            x = (outWidth - width) / 2;
            y = (outHeight - height) / 2;
            Matrix.setRotateM(position, 0, -rotation, 0, 0, 1);

            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            EGL14.eglInitialize(display, new int[1], 0, new int[1], 0);
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            EGL14.eglChooseConfig(display, new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE},
                    0, configs, 0, 1, count, 0);
            if (count[0] == 0) throw new IOException("Este móvil no permite convertir video.");
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            window = EGL14.eglCreateWindowSurface(display, configs[0], output, new int[]{EGL14.EGL_NONE}, 0);
            if (!EGL14.eglMakeCurrent(display, window, window, context)) throw new IOException("Error gráfico al preparar la conversión.");

            program = GLES20.glCreateProgram();
            attach(GLES20.GL_VERTEX_SHADER, "attribute vec4 a; uniform mat4 p; uniform mat4 c; varying vec2 t;"
                    + "void main() { gl_Position = p * vec4(a.xy, 0.0, 1.0); t = (c * vec4(a.zw, 0.0, 1.0)).xy; }");
            attach(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float; varying highp vec2 t; uniform samplerExternalOES s;"
                    + "void main() { gl_FragColor = texture2D(s, t); }");
            GLES20.glLinkProgram(program);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) throw new IOException("Error gráfico: " + GLES20.glGetProgramInfoLog(program));
            corners = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
            corners.put(new float[]{-1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1});

            int[] names = new int[1];
            GLES20.glGenTextures(1, names, 0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, names[0]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            texture = new SurfaceTexture(names[0]);
            thread.start();
            texture.setOnFrameAvailableListener(item -> {
                synchronized (lock) {
                    ready = true;
                    lock.notifyAll();
                }
            }, new Handler(thread.getLooper()));
            surface = new Surface(texture);
        }

        private void attach(int type, String code) throws IOException {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, code);
            GLES20.glCompileShader(shader);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) throw new IOException("Error gráfico: " + GLES20.glGetShaderInfoLog(shader));
            GLES20.glAttachShader(program, shader);
        }

        void draw(long timeUs) throws IOException, InterruptedException {
            synchronized (lock) {
                long limit = System.nanoTime() + 5_000_000_000L;
                while (!ready) {
                    long left = (limit - System.nanoTime()) / 1_000_000;
                    if (left <= 0) throw new IOException("La conversión se detuvo. Este móvil no pudo procesar el video.");
                    lock.wait(left);
                }
                ready = false;
            }
            texture.updateTexImage();
            texture.getTransformMatrix(crop);
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glViewport(x, y, width, height);
            GLES20.glUseProgram(program);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "p"), 1, false, position, 0);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "c"), 1, false, crop, 0);
            int corner = GLES20.glGetAttribLocation(program, "a");
            corners.position(0);
            GLES20.glEnableVertexAttribArray(corner);
            GLES20.glVertexAttribPointer(corner, 4, GLES20.GL_FLOAT, false, 16, corners);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            EGLExt.eglPresentationTimeANDROID(display, window, timeUs * 1000);
            if (!EGL14.eglSwapBuffers(display, window)) throw new IOException("Error gráfico durante la conversión.");
        }

        void release() {
            surface.release();
            texture.release();
            thread.quitSafely();
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(display, window);
            EGL14.eglDestroyContext(display, context);
            EGL14.eglReleaseThread();
        }
    }

    private Converter() { }
}
