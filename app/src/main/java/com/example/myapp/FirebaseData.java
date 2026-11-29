package com.example.myapp;

import com.google.firebase.firestore.FirebaseFirestoreException;
import com.google.firebase.firestore.FirebaseFirestore;

/**
 * Clase utilitaria final encargada de consultar los datos de Cloud Firestore.
 * Reemplaza a la antigua clase SupabaseData conservando la interfaz PerfilCallback.
 *
 * @author Francisco
 * @version 1.0
 */
public final class FirebaseData {

    /** Constructor privado para prevenir la instanciación de esta clase utilitaria. */
    private FirebaseData() {
    }

    /**
     * Interfaz de retorno (Callback) para la consulta asíncrona de perfiles de usuario.
     */
    public interface PerfilCallback {

        /**
         * Se ejecuta cuando el perfil se recupera correctamente.
         *
         * @param nombre Nombre público del usuario.
         * @param correo Correo electrónico asociado a la sesión.
         * @param rol    Rol del usuario ("vecino" o "administrador").
         */
        void onSuccess(String nombre, String correo, String rol);

        /**
         * Se ejecuta ante fallas de conexión o de permisos.
         *
         * @param mensaje Detalle del problema.
         */
        void onError(String mensaje);
    }

    /**
     * Obtiene el documento perfiles/{usuarioId} de Firestore.
     * Los errores de permisos o de sesión se informan con el texto "código 401", que es el
     * que LoginActivity ya utiliza para decidir si debe limpiar la sesión local.
     *
     * @param usuarioId    UID del usuario cuyo perfil se consulta.
     * @param correoSesion Correo que se retransmite al callback de éxito.
     * @param callback     Interfaz para retornar el resultado.
     */
    public static void obtenerPerfil(
            String usuarioId,
            String correoSesion,
            PerfilCallback callback) {

        if (usuarioId == null || usuarioId.trim().isEmpty()) {
            callback.onError("Falta el identificador de sesión.");
            return;
        }

        FirebaseFirestore.getInstance()
                .collection("perfiles")
                .document(usuarioId)
                .get()
                .addOnSuccessListener(documento -> {
                    if (!documento.exists()) {
                        callback.onError(
                                "No se encontró el perfil. Comprueba que "
                                        + "exista en Firestore y que las reglas "
                                        + "de seguridad permitan al usuario leerlo.");
                        return;
                    }

                    String nombre = documento.getString("nombre");
                    String rol = documento.getString("rol");

                    if (nombre == null || nombre.trim().isEmpty()
                            || rol == null || rol.trim().isEmpty()) {
                        callback.onError(
                                "El perfil no contiene un nombre o rol válido.");
                        return;
                    }

                    callback.onSuccess(nombre, correoSesion, rol);
                })
                .addOnFailureListener(e -> {
                    if (e instanceof FirebaseFirestoreException) {
                        FirebaseFirestoreException.Code codigo =
                                ((FirebaseFirestoreException) e).getCode();

                        if (codigo == FirebaseFirestoreException.Code.PERMISSION_DENIED
                                || codigo == FirebaseFirestoreException.Code.UNAUTHENTICATED) {
                            callback.onError(
                                    "Firebase respondió con el código 401. Detalle: "
                                            + e.getMessage());
                            return;
                        }
                    }

                    callback.onError(
                            "No se pudo obtener el perfil: " + e.getMessage());
                });
    }
}
