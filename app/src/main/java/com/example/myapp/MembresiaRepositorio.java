package com.example.myapp;

import android.content.ContentValues;
import android.content.Context;

import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.FirebaseFirestoreException;
import com.google.firebase.firestore.Query;
import com.google.firebase.firestore.WriteBatch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lógica de juntas vecinales: estado de membresía del usuario, búsqueda de juntas, solicitudes de
 * ingreso, aprobación o rechazo por el administrador, salida de la junta y creación de juntas.
 *
 * Se apoya en las colecciones y reglas ya existentes:
 * - membresias/{id}: solicitud (pendiente, aprobada, rechazada, retirada).
 * - membresias_activas/{uid}: garantiza UNA sola membresía vigente por usuario.
 * - juntas/{id}/miembros/{uid}: integrante efectivo (lo crea el administrador al aprobar).
 *
 * Cada operación de escritura es un WriteBatch atómico, de modo que las reglas de seguridad de
 * Firestore validan el conjunto completo. Ninguna escritura se hace sin conexión (se informa al
 * usuario) para no dejar solicitudes "en el aire".
 */
public final class MembresiaRepositorio {

    public enum Estado { SIN_JUNTA, PENDIENTE, MIEMBRO }

    /** Datos públicos de una junta. */
    public static final class Junta {
        public String id;
        public String nombre;
        public String direccion;
        public String administradorId;
        public String administradorNombre;
    }

    /** Solicitud de ingreso pendiente (vista del administrador). */
    public static final class Solicitud {
        public String membresiaId;
        public String usuarioId;
        public String nombre;
        public long solicitadaEn;
    }

    /** Situación del usuario respecto a las juntas. */
    public static final class Resultado {
        public Estado estado;
        public Junta junta;
        /** true si los datos provienen de SQLite porque no se pudo consultar el servidor. */
        public boolean desdeLocal;
    }

    public interface ResultadoListener {
        /** resultado es null cuando hay error y no hay datos locales que mostrar. */
        void onResultado(Resultado resultado, String error);
    }

    public interface JuntasListener {
        void onJuntas(List<Junta> juntas, String error);
    }

    public interface SolicitudesListener {
        void onSolicitudes(List<Solicitud> solicitudes, String error, boolean desdeLocal);
    }

    public interface AccionListener {
        void onFin(boolean ok, String mensaje);
    }

    private static final String SIN_CONEXION_ESCRITURA =
            "Necesitas conexión a Internet para realizar esta acción.";

    private MembresiaRepositorio() {
    }

    // ------------------------------------------------------------------
    // Estado de membresía
    // ------------------------------------------------------------------

    /**
     * Determina si el usuario no tiene junta, tiene una solicitud pendiente o es miembro.
     * Mantiene SQLite coherente: guarda la junta actual y borra los datos de una junta anterior
     * cuando el usuario ya no pertenece a ella. Si no hay conexión usa la junta guardada.
     *
     * @param context Contexto.
     * @param uid     UID del usuario autenticado.
     * @param rol     "administrador" o "vecino".
     * @param l       Resultado en el hilo principal.
     */
    public static void resolver(Context context, String uid, String rol, ResultadoListener l) {
        Context app = context.getApplicationContext();
        LocalStore store = LocalStore.get(app);
        store.asegurarPropietario(uid);
        FirebaseFirestore db = FirebaseFirestore.getInstance();

        if (UsuarioActual.ROL_ADMINISTRADOR.equals(rol)) {
            db.collection("juntas").whereEqualTo("administrador_id", uid).limit(1).get()
                    .addOnSuccessListener(snap -> {
                        if (snap.isEmpty()) {
                            terminarSinJunta(store, uid, l);
                        } else {
                            terminarMiembro(store, uid, aJunta(snap.getDocuments().get(0)), l);
                        }
                    })
                    .addOnFailureListener(e -> desdeLocal(store, uid, e, l));
            return;
        }

        db.collection("membresias_activas").document(uid).get().addOnSuccessListener(activa -> {
            String membresiaId = activa.exists() ? activa.getString("membresia_id") : null;
            String juntaId = activa.exists() ? activa.getString("junta_id") : null;

            if (membresiaId == null || juntaId == null) {
                terminarSinJunta(store, uid, l);
                return;
            }

            db.collection("membresias").document(membresiaId).get().addOnSuccessListener(m -> {
                String estado = m.getString("estado");

                if (!"pendiente".equals(estado) && !"aprobada".equals(estado)) {
                    terminarSinJunta(store, uid, l);
                    return;
                }

                db.collection("juntas").document(juntaId).get().addOnSuccessListener(j -> {
                    if (!j.exists()) {
                        terminarSinJunta(store, uid, l);
                    } else if ("aprobada".equals(estado)) {
                        terminarMiembro(store, uid, aJunta(j), l);
                    } else {
                        Resultado r = new Resultado();
                        r.estado = Estado.PENDIENTE;
                        r.junta = aJunta(j);
                        l.onResultado(r, null);
                    }
                }).addOnFailureListener(e -> desdeLocal(store, uid, e, l));

            }).addOnFailureListener(e -> desdeLocal(store, uid, e, l));

        }).addOnFailureListener(e -> desdeLocal(store, uid, e, l));
    }

    private static void terminarMiembro(LocalStore store, String uid, Junta junta,
                                        ResultadoListener l) {
        ContentValues anterior = store.obtenerJunta(uid);
        if (anterior != null && !junta.id.equals(anterior.getAsString("junta_id"))) {
            // cambió de junta: se elimina lo que quedó de la anterior
            store.limpiarJunta(anterior.getAsString("junta_id"));
        }
        store.guardarJunta(uid, junta.id, junta.nombre, junta.direccion, junta.administradorId);

        Resultado r = new Resultado();
        r.estado = Estado.MIEMBRO;
        r.junta = junta;
        l.onResultado(r, null);
    }

    private static void terminarSinJunta(LocalStore store, String uid, ResultadoListener l) {
        ContentValues anterior = store.obtenerJunta(uid);
        if (anterior != null) {
            // ya no pertenece: no debe conservar datos privados de esa comunidad
            store.limpiarJunta(anterior.getAsString("junta_id"));
        }
        Resultado r = new Resultado();
        r.estado = Estado.SIN_JUNTA;
        l.onResultado(r, null);
    }

    private static void desdeLocal(LocalStore store, String uid, Exception e,
                                   ResultadoListener l) {
        if (!esPermisoDenegado(e)) {
            ContentValues j = store.obtenerJunta(uid);
            if (j != null) {
                Junta junta = new Junta();
                junta.id = j.getAsString("junta_id");
                junta.nombre = j.getAsString("nombre");
                junta.direccion = j.getAsString("direccion");
                junta.administradorId = j.getAsString("administrador_id");

                Resultado r = new Resultado();
                r.estado = Estado.MIEMBRO;
                r.junta = junta;
                r.desdeLocal = true;
                l.onResultado(r, null);
                return;
            }
        }
        l.onResultado(null, mensaje(e, "No se pudo consultar tu junta."));
    }

    // ------------------------------------------------------------------
    // Búsqueda de juntas y solicitud de ingreso
    // ------------------------------------------------------------------

    /** Lista las juntas disponibles ordenadas por nombre (el filtro de texto lo hace la pantalla). */
    public static void listarJuntas(JuntasListener l) {
        FirebaseFirestore.getInstance().collection("juntas")
                .orderBy("nombre").limit(200).get()
                .addOnSuccessListener(snap -> {
                    List<Junta> lista = new ArrayList<>();
                    for (DocumentSnapshot d : snap.getDocuments()) {
                        lista.add(aJunta(d));
                    }
                    l.onJuntas(lista, null);
                })
                .addOnFailureListener(e ->
                        l.onJuntas(new ArrayList<>(), mensaje(e, "No se pudieron cargar las juntas.")));
    }

    /**
     * Envía una solicitud para unirse a una junta: crea la membresía pendiente y la marca como
     * la membresía vigente del usuario en un único batch (las reglas impiden tener dos).
     */
    public static void solicitar(Context context, String uid, String juntaId, AccionListener l) {
        if (!SyncManager.hayConexion(context)) {
            l.onFin(false, SIN_CONEXION_ESCRITURA);
            return;
        }

        FirebaseFirestore db = FirebaseFirestore.getInstance();
        DocumentReference membresia = db.collection("membresias").document();
        DocumentReference activa = db.collection("membresias_activas").document(uid);

        Map<String, Object> m = new HashMap<>();
        m.put("usuario_id", uid);
        m.put("junta_id", juntaId);
        m.put("estado", "pendiente");
        m.put("solicitada_en", FieldValue.serverTimestamp());

        Map<String, Object> a = new HashMap<>();
        a.put("membresia_id", membresia.getId());
        a.put("junta_id", juntaId);

        WriteBatch batch = db.batch();
        batch.set(membresia, m);
        batch.set(activa, a);

        batch.commit()
                .addOnSuccessListener(v -> l.onFin(true,
                        "Solicitud enviada. El administrador de la junta debe aprobarla."))
                .addOnFailureListener(e -> l.onFin(false, mensaje(e,
                        "No se pudo enviar la solicitud. Es posible que ya tengas una solicitud "
                                + "pendiente o pertenezcas a una junta.")));
    }

    // ------------------------------------------------------------------
    // Administrador: solicitudes
    // ------------------------------------------------------------------

    /**
     * Carga las solicitudes pendientes de la junta (solo el administrador de esa junta puede
     * leerlas) y las guarda en SQLite. Sin conexión se muestran las últimas guardadas.
     */
    public static void cargarSolicitudes(Context context, String juntaId, SolicitudesListener l) {
        LocalStore store = LocalStore.get(context);
        FirebaseFirestore db = FirebaseFirestore.getInstance();

        db.collection("membresias")
                .whereEqualTo("junta_id", juntaId)
                .whereEqualTo("estado", "pendiente")
                .orderBy("solicitada_en", Query.Direction.DESCENDING)
                .get()
                .addOnSuccessListener(snap -> {
                    List<DocumentSnapshot> docs = snap.getDocuments();
                    List<Solicitud> lista = new ArrayList<>();

                    if (docs.isEmpty()) {
                        store.reemplazarSolicitudes(juntaId, new ArrayList<>());
                        l.onSolicitudes(lista, null, false);
                        return;
                    }

                    int[] faltan = {docs.size()};
                    for (DocumentSnapshot d : docs) {
                        Solicitud s = new Solicitud();
                        s.membresiaId = d.getId();
                        s.usuarioId = d.getString("usuario_id");
                        s.solicitadaEn = d.getTimestamp("solicitada_en") == null
                                ? 0L : d.getTimestamp("solicitada_en").toDate().getTime();
                        s.nombre = "Vecino";
                        lista.add(s);

                        // el administrador puede leer el perfil de quien tiene una solicitud en su junta
                        db.collection("perfiles").document(s.usuarioId).get()
                                .addOnSuccessListener(p -> {
                                    if (p.exists() && p.getString("nombre") != null) {
                                        s.nombre = p.getString("nombre");
                                    }
                                    terminarSolicitudes(store, juntaId, lista, faltan, l);
                                })
                                .addOnFailureListener(e ->
                                        terminarSolicitudes(store, juntaId, lista, faltan, l));
                    }
                })
                .addOnFailureListener(e -> {
                    List<Solicitud> local = new ArrayList<>();
                    for (ContentValues f : store.solicitudes(juntaId)) {
                        Solicitud s = new Solicitud();
                        s.membresiaId = f.getAsString("id");
                        s.usuarioId = f.getAsString("usuario_id");
                        s.nombre = f.getAsString("usuario_nombre");
                        s.solicitadaEn = f.getAsLong("solicitada_en");
                        local.add(s);
                    }
                    l.onSolicitudes(local, mensaje(e, "No se pudieron cargar las solicitudes."), true);
                });
    }

    private static void terminarSolicitudes(LocalStore store, String juntaId,
                                            List<Solicitud> lista, int[] faltan,
                                            SolicitudesListener l) {
        faltan[0]--;
        if (faltan[0] > 0) {
            return;
        }

        Collections.sort(lista, (a, b) -> Long.compare(b.solicitadaEn, a.solicitadaEn));

        List<ContentValues> filas = new ArrayList<>();
        for (Solicitud s : lista) {
            ContentValues v = new ContentValues();
            v.put("id", s.membresiaId);
            v.put("junta_id", juntaId);
            v.put("usuario_id", s.usuarioId);
            v.put("usuario_nombre", s.nombre);
            v.put("estado", "pendiente");
            v.put("solicitada_en", s.solicitadaEn);
            filas.add(v);
        }
        store.reemplazarSolicitudes(juntaId, filas);
        l.onSolicitudes(lista, null, false);
    }

    public static void aprobar(Context context, String juntaId, Solicitud s, AccionListener l) {
        if (!SyncManager.hayConexion(context)) {
            l.onFin(false, SIN_CONEXION_ESCRITURA);
            return;
        }

        FirebaseFirestore db = FirebaseFirestore.getInstance();

        Map<String, Object> miembro = new HashMap<>();
        miembro.put("nombre", s.nombre);
        miembro.put("rol", UsuarioActual.ROL_VECINO);
        miembro.put("desde", FieldValue.serverTimestamp());

        WriteBatch batch = db.batch();
        batch.update(db.collection("membresias").document(s.membresiaId), "estado", "aprobada");
        batch.set(db.collection("juntas").document(juntaId)
                .collection("miembros").document(s.usuarioId), miembro);

        batch.commit()
                .addOnSuccessListener(v -> l.onFin(true, s.nombre + " ahora es integrante de la junta."))
                .addOnFailureListener(e -> l.onFin(false, mensaje(e,
                        "No se pudo aprobar la solicitud. Puede que ya haya sido resuelta.")));
    }

    /** Rechaza una solicitud: la marca como rechazada y libera la membresía vigente del vecino. */
    public static void rechazar(Context context, Solicitud s, AccionListener l) {
        if (!SyncManager.hayConexion(context)) {
            l.onFin(false, SIN_CONEXION_ESCRITURA);
            return;
        }

        FirebaseFirestore db = FirebaseFirestore.getInstance();

        WriteBatch batch = db.batch();
        batch.update(db.collection("membresias").document(s.membresiaId), "estado", "rechazada");
        batch.delete(db.collection("membresias_activas").document(s.usuarioId));

        batch.commit()
                .addOnSuccessListener(v -> l.onFin(true, "Solicitud rechazada."))
                .addOnFailureListener(e -> l.onFin(false, mensaje(e,
                        "No se pudo rechazar la solicitud. Puede que ya haya sido resuelta.")));
    }

    // ------------------------------------------------------------------
    // Salir de una junta y crear una junta
    // ------------------------------------------------------------------

    public static void salir(Context context, String uid, String juntaId, AccionListener l) {
        if (!SyncManager.hayConexion(context)) {
            l.onFin(false, SIN_CONEXION_ESCRITURA);
            return;
        }

        LocalStore store = LocalStore.get(context);
        FirebaseFirestore db = FirebaseFirestore.getInstance();

        db.collection("membresias_activas").document(uid).get().addOnSuccessListener(activa -> {
            String membresiaId = activa.exists() ? activa.getString("membresia_id") : null;

            if (membresiaId == null) {
                store.limpiarJunta(juntaId);
                l.onFin(true, "Ya no perteneces a ninguna junta.");
                return;
            }

            WriteBatch batch = db.batch();
            batch.update(db.collection("membresias").document(membresiaId), "estado", "retirada");
            batch.delete(db.collection("membresias_activas").document(uid));
            batch.delete(db.collection("juntas").document(juntaId)
                    .collection("miembros").document(uid));

            batch.commit()
                    .addOnSuccessListener(v -> {
                        store.limpiarJunta(juntaId);
                        l.onFin(true, "Saliste de la junta. Se borraron sus datos de este teléfono.");
                    })
                    .addOnFailureListener(e -> l.onFin(false,
                            mensaje(e, "No se pudo salir de la junta.")));

        }).addOnFailureListener(e -> l.onFin(false, mensaje(e, "No se pudo salir de la junta.")));
    }

    /**
     * Un administrador crea su junta (una por administrador) y queda registrado como
     * integrante con rol administrador, en un único batch.
     */
    public static void crearJunta(Context context, String uid, String nombreAdmin, String nombre,
                                  String direccion, AccionListener l) {
        if (!SyncManager.hayConexion(context)) {
            l.onFin(false, SIN_CONEXION_ESCRITURA);
            return;
        }

        FirebaseFirestore db = FirebaseFirestore.getInstance();

        db.collection("juntas").whereEqualTo("administrador_id", uid).limit(1).get()
                .addOnSuccessListener(snap -> {
                    if (!snap.isEmpty()) {
                        l.onFin(false, "Ya administras una junta.");
                        return;
                    }

                    DocumentReference junta = db.collection("juntas").document();

                    Map<String, Object> j = new HashMap<>();
                    j.put("nombre", nombre);
                    if (direccion != null && !direccion.isEmpty()) {
                        j.put("direccion", direccion);
                    }
                    j.put("administrador_id", uid);
                    j.put("administrador_nombre", nombreAdmin);
                    j.put("creada_en", FieldValue.serverTimestamp());

                    Map<String, Object> m = new HashMap<>();
                    m.put("nombre", nombreAdmin);
                    m.put("rol", UsuarioActual.ROL_ADMINISTRADOR);
                    m.put("desde", FieldValue.serverTimestamp());

                    WriteBatch batch = db.batch();
                    batch.set(junta, j);
                    batch.set(junta.collection("miembros").document(uid), m);

                    batch.commit()
                            .addOnSuccessListener(v -> l.onFin(true, "Junta creada correctamente."))
                            .addOnFailureListener(e -> l.onFin(false,
                                    mensaje(e, "No se pudo crear la junta.")));
                })
                .addOnFailureListener(e -> l.onFin(false, mensaje(e, "No se pudo crear la junta.")));
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    private static Junta aJunta(DocumentSnapshot d) {
        Junta j = new Junta();
        j.id = d.getId();
        j.nombre = d.getString("nombre");
        j.direccion = d.getString("direccion");
        j.administradorId = d.getString("administrador_id");
        j.administradorNombre = d.getString("administrador_nombre");
        return j;
    }

    private static boolean esPermisoDenegado(Exception e) {
        return e instanceof FirebaseFirestoreException
                && ((FirebaseFirestoreException) e).getCode()
                == FirebaseFirestoreException.Code.PERMISSION_DENIED;
    }

    private static String mensaje(Exception e, String porDefecto) {
        if (e instanceof FirebaseFirestoreException) {
            FirebaseFirestoreException.Code c = ((FirebaseFirestoreException) e).getCode();
            if (c == FirebaseFirestoreException.Code.UNAVAILABLE) {
                return SyncManager.ERROR_SIN_CONEXION;
            }
        }
        return porDefecto;
    }
}
