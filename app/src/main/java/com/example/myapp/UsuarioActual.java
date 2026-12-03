package com.example.myapp;

import android.content.ContentValues;
import android.content.Context;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

/**
 * Acceso rápido a los datos del usuario autenticado: su UID (Firebase Authentication)
 * y su perfil guardado en SQLite (nombre, correo y rol).
 */
public final class UsuarioActual {

    public static final String ROL_ADMINISTRADOR = "administrador";
    public static final String ROL_VECINO = "vecino";

    private UsuarioActual() {
    }

    /** UID del usuario con sesión iniciada, o null si no hay sesión. */
    public static String uid() {
        FirebaseUser u = FirebaseAuth.getInstance().getCurrentUser();
        return u == null ? null : u.getUid();
    }

    /** Perfil local (usuario_id, nombre, correo, rol) o null si aún no se guardó. */
    public static ContentValues perfil(Context context, String uid) {
        RedVecinaDBHelper helper = new RedVecinaDBHelper(context.getApplicationContext());
        try {
            return helper.obtenerPerfil(uid);
        } finally {
            helper.close();
        }
    }

    /** Rol del usuario; si el perfil local no está disponible se asume vecino (el menos privilegiado). */
    public static String rol(Context context, String uid) {
        ContentValues p = perfil(context, uid);
        String rol = p == null ? null : p.getAsString(RedVecinaDBHelper.COLUMNA_ROL);
        return ROL_ADMINISTRADOR.equals(rol) ? ROL_ADMINISTRADOR : ROL_VECINO;
    }

    /** Nombre del usuario para mostrarlo como autor; "Vecino" si no hay perfil local. */
    public static String nombre(Context context, String uid) {
        ContentValues p = perfil(context, uid);
        String nombre = p == null ? null : p.getAsString(RedVecinaDBHelper.COLUMNA_NOMBRE);
        return nombre == null || nombre.trim().isEmpty() ? "Vecino" : nombre;
    }
}
