package app.enviatv;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {
    private static final int PICK_VIDEO = 1, PICK_SUBTITLE = 2;
    private Session session;
    private Spinner tvs;
    private List<Dlna.Tv> shown;
    private boolean draggingPosition, draggingVolume;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.main);
        session = Session.get(this);
        tvs = findViewById(R.id.tvs);
        EditText ip = findViewById(R.id.ip);

        click(R.id.search, () -> session.search(ip.getText().toString()));
        click(R.id.pick_video, () -> pick(PICK_VIDEO));
        click(R.id.pick_subtitle, () -> { if (session.subtitle != null) session.chooseSubtitle(null); else pick(PICK_SUBTITLE); });
        click(R.id.send, () -> { if (session.busy) session.stop(); else send(); });
        click(R.id.convert, () -> session.convert = ((CheckBox) findViewById(R.id.convert)).isChecked());
        click(R.id.back, () -> session.seek(session.position - 10));
        click(R.id.forward, () -> session.seek(session.position + 10));
        click(R.id.pause, () -> session.togglePause());
        click(R.id.stop, () -> session.stop());
        click(R.id.report, this::shareReport);

        tvs.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int index, long id) {
                if (index < session.tvs.size()) session.selected = session.tvs.get(index);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        ((SeekBar) findViewById(R.id.position)).setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean user) {
                if (user) text(R.id.time, Dlna.formatTime(value));
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { draggingPosition = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) { draggingPosition = false; session.seek(bar.getProgress()); }
        });
        ((SeekBar) findViewById(R.id.volume)).setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean user) { }
            @Override public void onStartTrackingTouch(SeekBar bar) { draggingVolume = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) { draggingVolume = false; session.setVolume(bar.getProgress()); }
        });
        if (saved == null) {
            receive(getIntent());
            if (session.tvs.isEmpty()) session.search("");
        }
    }

    @Override protected void onStart() {
        super.onStart();
        session.listener = this::refresh;
        refresh();
    }

    @Override protected void onStop() {
        session.listener = null;
        super.onStop();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        receive(intent);
    }

    /** Video recibido con Compartir desde la galería u otra app. */
    @SuppressWarnings("deprecation")
    private void receive(Intent intent) {
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return;
        Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri != null && "content".equals(uri.getScheme())) session.choose(uri);
    }

    private void pick(int code) {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(code == PICK_VIDEO ? "video/*" : "*/*"), code);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        if (code == PICK_VIDEO) session.choose(data.getData());
        if (code == PICK_SUBTITLE) session.chooseSubtitle(data.getData());
    }

    private void send() {
        // Sin este permiso el envío funciona igual; solo no se ve la notificación.
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        startForegroundService(new Intent(this, CastService.class));
    }

    private void shareReport() {
        startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, session.report()), "Enviar diagnóstico"));
    }

    private void refresh() {
        if (shown != session.tvs) {
            shown = session.tvs;
            List<String> names = new ArrayList<>();
            for (Dlna.Tv tv : shown) names.add(tv.name);
            if (names.isEmpty()) names.add("Ninguna TV");
            ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, names);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            tvs.setAdapter(adapter);
            tvs.setSelection(Math.max(0, shown.indexOf(session.selected)));
        }
        tvs.setEnabled(!shown.isEmpty());
        Button search = findViewById(R.id.search);
        search.setEnabled(!session.searching);
        search.setText(session.searching ? "Buscando…" : "Buscar");
        text(R.id.video_name, session.videoName == null ? "Ningún video elegido" : session.videoName);
        text(R.id.subtitle_name, session.subtitleName == null ? "Sin subtítulos" : session.subtitleName);
        ((Button) findViewById(R.id.pick_subtitle)).setText(session.subtitle == null ? "Subtítulos" : "Quitar");
        text(R.id.warning, session.warning == null ? "" : session.warning);
        show(R.id.warning, session.warning != null);
        CheckBox convert = findViewById(R.id.convert);
        show(R.id.convert, session.warning != null);
        convert.setChecked(session.convert);
        convert.setEnabled(!session.busy);
        findViewById(R.id.pick_video).setEnabled(!session.busy);
        Button send = findViewById(R.id.send);
        send.setEnabled(session.selected != null && session.video != null || session.busy);
        send.setText(session.busy ? "Cancelar" : "Enviar a la TV");

        show(R.id.controls, session.active);
        SeekBar position = findViewById(R.id.position);
        position.setEnabled(session.duration > 0);
        if (!draggingPosition) {
            position.setMax(Math.max(session.duration, 1));
            position.setProgress(session.position);
            text(R.id.time, Dlna.formatTime(session.position));
        }
        text(R.id.total, Dlna.formatTime(session.duration));
        ImageButton pause = findViewById(R.id.pause);
        pause.setImageResource(session.paused ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause);
        pause.setContentDescription(session.paused ? "Reanudar" : "Pausar");
        show(R.id.volume_row, session.volume >= 0);
        if (!draggingVolume) ((SeekBar) findViewById(R.id.volume)).setProgress(Math.max(0, session.volume));

        TextView status = findViewById(R.id.status);
        status.setText(session.status);
        status.setTextColor(getColor(session.error ? R.color.error : R.color.normal));
    }

    private void click(int id, Runnable action) { findViewById(id).setOnClickListener(view -> action.run()); }
    private void text(int id, String value) { ((TextView) findViewById(id)).setText(value); }
    private void show(int id, boolean visible) { findViewById(id).setVisibility(visible ? View.VISIBLE : View.GONE); }
}
