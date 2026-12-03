package com.example.myapp;

import android.os.Bundle;
import android.view.View;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Pantalla para que un administrador cree su junta vecinal. Queda registrado como administrador
 * y como primer integrante. Un administrador solo puede crear una junta.
 */
public class CrearJuntaActivity extends AppCompatActivity {

    private static final int NOMBRE_MIN = 3;
    private static final int NOMBRE_MAX = 80;
    private static final int DIRECCION_MAX = 120;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_crear_junta);

        NavigationHelper.configurarNavegacion(this);

        String uid = UsuarioActual.uid();
        if (uid == null || !UsuarioActual.ROL_ADMINISTRADOR.equals(UsuarioActual.rol(this, uid))) {
            Toast.makeText(this, "Solo un administrador puede crear una junta.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        EditText etNombre = findViewById(R.id.etNombreJunta);
        EditText etDireccion = findViewById(R.id.etDireccionJunta);
        View btnGuardar = findViewById(R.id.btnGuardarJunta);

        btnGuardar.setOnClickListener(v -> {
            String nombre = etNombre.getText().toString().trim();
            String direccion = etDireccion.getText().toString().trim();

            if (nombre.length() < NOMBRE_MIN || nombre.length() > NOMBRE_MAX) {
                etNombre.setError("El nombre debe tener entre " + NOMBRE_MIN + " y "
                        + NOMBRE_MAX + " caracteres.");
                return;
            }
            if (direccion.length() > DIRECCION_MAX) {
                etDireccion.setError("Máximo " + DIRECCION_MAX + " caracteres.");
                return;
            }

            btnGuardar.setEnabled(false);

            MembresiaRepositorio.crearJunta(this, uid, UsuarioActual.nombre(this, uid),
                    nombre, direccion, (ok, mensaje) -> {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        Toast.makeText(this, mensaje, Toast.LENGTH_LONG).show();
                        if (ok) {
                            finish();
                        } else {
                            btnGuardar.setEnabled(true);
                        }
                    });
        });
    }
}
