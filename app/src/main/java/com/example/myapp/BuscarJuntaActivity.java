package com.example.myapp;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pantalla para que un vecino sin junta busque su comunidad y envíe una solicitud de ingreso.
 * Solo se ofrece a vecinos que no tienen junta ni una solicitud pendiente: la regla de una sola
 * membresía también la imponen las reglas de seguridad de Firestore.
 */
public class BuscarJuntaActivity extends AppCompatActivity {

    private String uid;
    private final List<MembresiaRepositorio.Junta> todas = new ArrayList<>();

    private TextView tvMensaje;
    private EditText etBuscar;
    private ViewGroup contenedor;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_buscar_junta);

        NavigationHelper.configurarNavegacion(this);

        uid = UsuarioActual.uid();
        if (uid == null || UsuarioActual.ROL_ADMINISTRADOR.equals(UsuarioActual.rol(this, uid))) {
            Toast.makeText(this, "Los administradores crean su propia junta.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        tvMensaje = findViewById(R.id.tvMensajeBusqueda);
        etBuscar = findViewById(R.id.etBuscarJunta);
        contenedor = findViewById(R.id.contenedorJuntas);

        etBuscar.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                mostrarLista();
            }
        });

        // primero se comprueba que el vecino realmente pueda solicitar
        MembresiaRepositorio.resolver(this, uid, UsuarioActual.ROL_VECINO, (r, error) -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (r == null) {
                etBuscar.setVisibility(View.GONE);
                tvMensaje.setText(error);
            } else if (r.estado != MembresiaRepositorio.Estado.SIN_JUNTA) {
                etBuscar.setVisibility(View.GONE);
                tvMensaje.setText("Ya perteneces a una junta o tienes una solicitud pendiente. "
                        + "Solo se puede pertenecer a una junta a la vez.");
            } else {
                cargarJuntas();
            }
        });
    }

    private void cargarJuntas() {
        MembresiaRepositorio.listarJuntas((juntas, error) -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            todas.clear();
            todas.addAll(juntas);
            if (error != null) {
                tvMensaje.setText(error);
            }
            mostrarLista();
        });
    }

    private void mostrarLista() {
        contenedor.removeAllViews();
        String filtro = etBuscar.getText().toString().trim().toLowerCase(Locale.ROOT);
        LayoutInflater inflater = LayoutInflater.from(this);
        int visibles = 0;

        for (MembresiaRepositorio.Junta j : todas) {
            String nombre = j.nombre == null ? "" : j.nombre;
            String direccion = j.direccion == null ? "" : j.direccion;
            if (!filtro.isEmpty()
                    && !nombre.toLowerCase(Locale.ROOT).contains(filtro)
                    && !direccion.toLowerCase(Locale.ROOT).contains(filtro)) {
                continue;
            }

            View item = inflater.inflate(R.layout.item_junta, contenedor, false);
            ((TextView) item.findViewById(R.id.tvItemJuntaNombre)).setText(nombre);

            TextView tvDireccion = item.findViewById(R.id.tvItemJuntaDireccion);
            tvDireccion.setVisibility(direccion.isEmpty() ? View.GONE : View.VISIBLE);
            tvDireccion.setText(direccion);

            item.setOnClickListener(v -> mostrarDetalle(j));
            contenedor.addView(item);
            visibles++;
        }

        if (etBuscar.getVisibility() == View.VISIBLE) {
            if (todas.isEmpty()) {
                tvMensaje.setText("Todavía no hay juntas registradas.");
            } else if (visibles == 0) {
                tvMensaje.setText("No se encontraron juntas con ese texto.");
            } else {
                tvMensaje.setText("Toca una junta para ver su información y solicitar unirte.");
            }
        }
    }

    private void mostrarDetalle(MembresiaRepositorio.Junta j) {
        StringBuilder sb = new StringBuilder();
        sb.append("Dirección: ")
                .append(j.direccion == null || j.direccion.isEmpty() ? "no indicada" : j.direccion);
        sb.append("\nAdministrador: ")
                .append(j.administradorNombre == null || j.administradorNombre.isEmpty()
                        ? "no disponible" : j.administradorNombre);

        new AlertDialog.Builder(this)
                .setTitle(j.nombre)
                .setMessage(sb.toString())
                .setPositiveButton("Solicitar unirme", (d, w) -> solicitar(j))
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void solicitar(MembresiaRepositorio.Junta j) {
        MembresiaRepositorio.solicitar(this, uid, j.id, (ok, mensaje) -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            Toast.makeText(this, mensaje, Toast.LENGTH_LONG).show();
            if (ok) {
                finish();
            }
        });
    }
}
