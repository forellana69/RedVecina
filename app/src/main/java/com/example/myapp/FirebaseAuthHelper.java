package com.example.myapp;

import com.google.firebase.FirebaseNetworkException;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException;
import com.google.firebase.auth.FirebaseAuthInvalidUserException;
import com.google.firebase.auth.FirebaseAuthUserCollisionException;
import com.google.firebase.auth.FirebaseAuthWeakPasswordException;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;

import java.util.HashMap;
import java.util.Map;

/**
 * Clase utilitaria final encargada de gestionar el registro y el inicio de sesión mediante
 * Firebase Authentication. Reemplaza a la antigua clase SupabaseAuth conservando la misma
 * forma de uso (métodos registrar e iniciarSesion con un Callback de éxito o error).
 * Al registrar, además de crear la cuenta en Authentication, crea el documento del perfil
 * en la colección "perfiles" de Cloud Firestore (equivalente al trigger crear_perfil_usuario
 * que existía en Supabase).
 *
 * @author Francisco
 * @version 1.0
 */
public final class FirebaseAuthHelper {

    /** Constructor privado para prevenir la instanciación de esta clase utilitaria. */
    private FirebaseAuthHelper() {
    }

    /**
     * Interfaz de retorno (Callback) destinada a capturar los resultados de los flujos
     * de autenticación asíncronos.
     */
    public interface Callback {

        /**
         * Se ejecuta cuando la operación termina correctamente.
         *
         * @param usuarioId Identificador único (UID) del usuario autenticado en Firebase.
         */
        void onSuccess(String usuarioId);

        /**
         * Se ejecuta ante fallas de red, credenciales incorrectas o rechazo del servidor.
         *
         * @param message Mensaje descriptivo con el motivo del fallo.
         */
        void onError(String message);
    }

    /**
     * Registra una nueva cuenta en Firebase Authentication y crea su perfil en Firestore.
     * Si la creación del perfil falla, la cuenta recién creada se elimina para no dejar
     * usuarios sin perfil.
     *
     * @param nombre     Nombre completo o alias que se asociará al perfil del usuario.
     * @param correo     Correo electrónico que servirá como credencial de acceso.
     * @param contrasena Clave de seguridad de la cuenta.
     * @param rol        Rol comunitario asignado al usuario ("vecino" o "administrador").
     * @param callback   Interfaz para gestionar los eventos de éxito o error.
     */
    public static void registrar(
            String nombre,
            String correo,
            String contrasena,
            String rol,
            Callback callback) {

        FirebaseAuth auth = FirebaseAuth.getInstance();

        auth.createUserWithEmailAndPassword(correo, contrasena)
                .addOnSuccessListener(resultado -> {
                    FirebaseUser usuario = resultado.getUser();

                    if (usuario == null) {
                        callback.onError("No se pudo crear la cuenta.");
                        return;
                    }

                    Map<String, Object> perfil = new HashMap<>();
                    perfil.put("nombre", nombre);
                    perfil.put("rol", rol);
                    perfil.put("creado_en", FieldValue.serverTimestamp());

                    FirebaseFirestore.getInstance()
                            .collection("perfiles")
                            .document(usuario.getUid())
                            .set(perfil)
                            .addOnSuccessListener(
                                    v -> callback.onSuccess(usuario.getUid()))
                            .addOnFailureListener(e ->
                                    usuario.delete().addOnCompleteListener(t -> {
                                        auth.signOut();
                                        callback.onError(
                                                "No se pudo crear el perfil: "
                                                        + mensajeAmigable(e));
                                    }));
                })
                .addOnFailureListener(e -> callback.onError(mensajeAmigable(e)));
    }

    /**
     * Valida las credenciales del usuario e inicia la sesión con Firebase Authentication.
     *
     * @param correo     Correo electrónico registrado del usuario.
     * @param contrasena Clave de seguridad asociada a la cuenta.
     * @param callback   Interfaz para gestionar los eventos de éxito o error.
     */
    public static void iniciarSesion(
            String correo,
            String contrasena,
            Callback callback) {

        FirebaseAuth.getInstance()
                .signInWithEmailAndPassword(correo, contrasena)
                .addOnSuccessListener(resultado -> {
                    FirebaseUser usuario = resultado.getUser();

                    if (usuario == null) {
                        callback.onError(
                                "Firebase no devolvió los datos del usuario.");
                        return;
                    }

                    callback.onSuccess(usuario.getUid());
                })
                .addOnFailureListener(e -> callback.onError(mensajeAmigable(e)));
    }

    /**
     * Traduce las excepciones de Firebase a mensajes claros en español, equivalentes a los
     * que antes devolvía SupabaseAuth.
     *
     * @param e Excepción capturada durante el proceso.
     * @return Mensaje explicativo para el usuario final.
     */
    private static String mensajeAmigable(Exception e) {
        if (e instanceof FirebaseAuthUserCollisionException) {
            return "Ya existe una cuenta registrada con ese correo.";
        }

        if (e instanceof FirebaseAuthWeakPasswordException) {
            return "Firebase rechazó la contraseña. Revisa los requisitos.";
        }

        if (e instanceof FirebaseAuthInvalidUserException
                || e instanceof FirebaseAuthInvalidCredentialsException) {
            return "El correo o la contraseña son incorrectos.";
        }

        if (e instanceof FirebaseNetworkException) {
            return "No se pudo conectar con el servidor. Revisa tu conexión.";
        }

        String mensaje = e.getMessage();

        return mensaje == null
                ? "No se pudo conectar con Firebase."
                : mensaje;
    }
}
