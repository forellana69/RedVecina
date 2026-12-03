package com.example.myapp;

import android.content.ContentValues;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

/**
 * Centro de la membresía del usuario. Según su situación muestra:
 * - Sin junta: opción de buscar una junta (vecino) o crear la suya (administrador).
 * - Solicitud pendiente: la junta a la que pidió unirse.
 * - Miembro: información de la junta, su administrador e integrantes; el administrador accede
 *   a las solicitudes de ingreso y el vecino puede salir de la junta.
 *
 * Al confirmarse la membresía se sincroniza el contenido de la junta (chat, avisos, debate...)
 * con SQLite: la primera vez baja el historial y después solo las novedades.
 */
public class MiJuntaActivity extends AppCompatActivity {

    private String uid;
    private String rol;
    private MembresiaRepositorio.Junta juntaActual;

    private TextView tvEstado;
    private TextView tvMensaje;
    private View cardJunta;
    private TextView tvNombre;
    private TextView tvDireccion;
    private TextView tvAdministrador;
    private View btnBuscar;
    private View btnCrear;
    private View btnSolicitudes;
    private View btnSalir;
    private TextView tvTituloIntegrantes;
    private ViewGroup contenedorMiembros;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_mi_junta);

        NavigationHelper.configurarNavegacion(this);

        uid = UsuarioActual.uid();
        if (uid == null) {
            startActivity(new Intent(this, LoginActivity.class));
            finish();
            return;
        }
        rol = UsuarioActual.rol(this, uid);

        tvEstado = findViewById(R.id.tvEstadoJunta);
        tvMensaje = findViewById(R.id.tvMensajeJunta);
        cardJunta = findViewById(R.id.cardJunta);
        tvNombre = findViewById(R.id.tvJuntaNombre);
        tvDireccion = findViewById(R.id.tvJuntaDireccion);
        tvAdministrador = findViewById(R.id.tvJuntaAdministrador);
        btnBuscar = findViewById(R.id.btnBuscarJunta);
        btnCrear = findViewById(R.id.btnCrearJunta);
        btnSolicitudes = findViewById(R.id.btnSolicitudes);
        btnSalir = findViewById(R.id.btnSalirJunta);
        tvTituloIntegrantes = findViewById(R.id.tvTituloIntegrantes);
        contenedorMiembros = findViewById(R.id.contenedorMiembros);

        btnBuscar.setOnClickListener(v ->
                startActivity(new Intent(this, BuscarJuntaActivity.class)));

        btnCrear.setOnClickListener(v ->
                startActivity(new Intent(this, CrearJuntaActivity.class)));

        btnSolicitudes.setOnClickListener(v -> {
            if (juntaActual == null) {
                return;
            }
            Intent intent = new Intent(this, SolicitudesActivity.class);
            intent.putExtra("junta_id", juntaActual.id);
            startActivity(intent);
        });

        btnSalir.setOnClickListener(v -> confirmarSalida());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (uid != null) {
            cargar();
        }
    }

    private void cargar() {
        tvEstado.setText("Mi junta");
        tvMensaje.setText("Cargando información de tu junta...");
        cardJunta.setVisibility(View.GONE);
        btnBuscar.setVisibility(View.GONE);
        btnCrear.setVisibility(View.GONE);
        btnSolicitudes.setVisibility(View.GONE);
        btnSalir.setVisibility(View.GONE);
        tvTituloIntegrantes.setVisibility(View.GONE);
        contenedorMiembros.removeAllViews();

        MembresiaRepositorio.resolver(this, uid, rol, (resultado, error) -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (resultado == null) {
                tvMensaje.setText(error);
                return;
            }
            mostrar(resultado);
        });
    }

    private void mostrar(MembresiaRepositorio.Resultado r) {
        boolean admin = UsuarioActual.ROL_ADMINISTRADOR.equals(rol);

        switch (r.estado) {
            case SIN_JUNTA:
                juntaActual = null;
                tvEstado.setText("Sin junta");
                if (admin) {
                    tvMensaje.setText("Aún no tienes una junta. Créala para que los vecinos "
                            + "puedan encontrarla y enviarte solicitudes de ingreso.");
                    btnCrear.setVisibility(View.VISIBLE);
                } else {
                    tvMensaje.setText("Aún no perteneces a ninguna junta. Busca la tuya y envía "
                            + "una solicitud: el administrador deberá aceptarla.");
                    btnBuscar.setVisibility(View.VISIBLE);
                }
                break;

            case PENDIENTE:
                juntaActual = r.junta;
                tvEstado.setText("Solicitud pendiente");
                tvMensaje.setText("Tu solicitud está pendiente de aprobación por el "
                        + "administrador. Al aceptarla verás aquí la información de la junta.");
                llenarJunta(r.junta);
                break;

            default:
                juntaActual = r.junta;
                tvEstado.setText("Mi junta");
                llenarJunta(r.junta);
                tvTituloIntegrantes.setVisibility(View.VISIBLE);
                renderMiembros();

                if (admin) {
                    btnSolicitudes.setVisibility(View.VISIBLE);
                } else {
                    btnSalir.setVisibility(View.VISIBLE);
                }

                if (r.desdeLocal) {
                    tvMensaje.setText(SyncManager.ERROR_SIN_CONEXION);
                } else {
                    tvMensaje.setText(admin
                            ? "Eres el administrador de esta junta."
                            : "Eres integrante de esta junta.");
                    sincronizar(r.junta.id);
                }
                break;
        }
    }

    private void llenarJunta(MembresiaRepositorio.Junta j) {
        cardJunta.setVisibility(View.VISIBLE);
        tvNombre.setText(j.nombre);

        boolean hayDireccion = j.direccion != null && !j.direccion.isEmpty();
        tvDireccion.setVisibility(hayDireccion ? View.VISIBLE : View.GONE);
        tvDireccion.setText(hayDireccion ? "Dirección: " + j.direccion : "");

        boolean hayAdmin = j.administradorNombre != null && !j.administradorNombre.isEmpty();
        tvAdministrador.setText(hayAdmin
                ? "Administrador: " + j.administradorNombre
                : "Administrador: no disponible");
    }

    private void sincronizar(String juntaId) {
        SyncManager.sincronizarJunta(this, juntaId, (ok, cambios, error) -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            renderMiembros();
            if (!ok && error != null) {
                tvMensaje.setText(error);
            }
        });
    }

    private void renderMiembros() {
        if (juntaActual == null) {
            return;
        }
        contenedorMiembros.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);

        for (ContentValues m : LocalStore.get(this).miembros(juntaActual.id)) {
            View item = inflater.inflate(R.layout.item_miembro, contenedorMiembros, false);
            ((TextView) item.findViewById(R.id.tvMiembroNombre))
                    .setText(m.getAsString("nombre"));
            ((TextView) item.findViewById(R.id.tvMiembroRol)).setText(
                    UsuarioActual.ROL_ADMINISTRADOR.equals(m.getAsString("rol"))
                            ? "Administrador" : "Vecino");
            contenedorMiembros.addView(item);
        }
    }

    private void confirmarSalida() {
        if (juntaActual == null) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Salir de la junta")
                .setMessage("Dejarás de recibir los avisos, el chat y las alertas de esta junta, "
                        + "y se borrarán sus datos de este teléfono. Para volver tendrás que "
                        + "enviar una nueva solicitud.")
                .setPositiveButton("Salir", (d, w) ->
                        MembresiaRepositorio.salir(this, uid, juntaActual.id, (ok, mensaje) -> {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            Toast.makeText(this, mensaje, Toast.LENGTH_LONG).show();
                            if (ok) {
                                cargar();
                            }
                        }))
                .setNegativeButton("Cancelar", null)
                .show();
    }
}
