package com.example.myapp;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.util.List;

/**
 * Bandeja del administrador con las solicitudes de ingreso pendientes de su junta. Puede aceptar
 * o rechazar cada una. Las reglas de Firestore impiden gestionar solicitudes de otras juntas.
 */
public class SolicitudesActivity extends AppCompatActivity {

    private String juntaId;
    private TextView tvMensaje;
    private ViewGroup contenedor;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_solicitudes);

        NavigationHelper.configurarNavegacion(this);

        String uid = UsuarioActual.uid();
        juntaId = getIntent().getStringExtra("junta_id");

        if (uid == null || juntaId == null
                || !UsuarioActual.ROL_ADMINISTRADOR.equals(UsuarioActual.rol(this, uid))) {
            Toast.makeText(this, "Solo el administrador puede ver las solicitudes.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        tvMensaje = findViewById(R.id.tvMensajeSolicitudes);
        contenedor = findViewById(R.id.contenedorSolicitudes);

        cargar();
    }

    private void cargar() {
        tvMensaje.setText("Cargando solicitudes...");

        MembresiaRepositorio.cargarSolicitudes(this, juntaId, (lista, error, desdeLocal) -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            mostrar(lista);

            if (error != null) {
                tvMensaje.setText(error);
            } else if (lista.isEmpty()) {
                tvMensaje.setText("No hay solicitudes pendientes.");
            } else {
                tvMensaje.setText("Estas personas quieren unirse a tu junta.");
            }
        });
    }

    private void mostrar(List<MembresiaRepositorio.Solicitud> lista) {
        contenedor.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);

        for (MembresiaRepositorio.Solicitud s : lista) {
            View item = inflater.inflate(R.layout.item_solicitud, contenedor, false);

            ((TextView) item.findViewById(R.id.tvSolicitudNombre)).setText(s.nombre);
            ((TextView) item.findViewById(R.id.tvSolicitudFecha))
                    .setText("Solicitó unirse el " + Fechas.fechaHora(s.solicitadaEn));

            View aceptar = item.findViewById(R.id.btnAceptarSolicitud);
            View rechazar = item.findViewById(R.id.btnRechazarSolicitud);

            aceptar.setOnClickListener(v -> {
                aceptar.setEnabled(false);
                rechazar.setEnabled(false);
                MembresiaRepositorio.aprobar(this, juntaId, s, (ok, mensaje) ->
                        alTerminar(ok, mensaje, aceptar, rechazar));
            });

            rechazar.setOnClickListener(v ->
                    new AlertDialog.Builder(this)
                            .setTitle("Rechazar solicitud")
                            .setMessage("¿Rechazar la solicitud de " + s.nombre + "?")
                            .setPositiveButton("Rechazar", (d, w) -> {
                                aceptar.setEnabled(false);
                                rechazar.setEnabled(false);
                                MembresiaRepositorio.rechazar(this, s, (ok, mensaje) ->
                                        alTerminar(ok, mensaje, aceptar, rechazar));
                            })
                            .setNegativeButton("Cancelar", null)
                            .show());

            contenedor.addView(item);
        }
    }

    private void alTerminar(boolean ok, String mensaje, View aceptar, View rechazar) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        Toast.makeText(this, mensaje, Toast.LENGTH_LONG).show();
        if (ok) {
            cargar();
        } else {
            aceptar.setEnabled(true);
            rechazar.setEnabled(true);
        }
    }
}
