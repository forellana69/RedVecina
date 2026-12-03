package com.example.myapp;

import android.content.ContentValues;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

import com.google.firebase.Timestamp;
import com.google.firebase.firestore.CollectionReference;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.FirebaseFirestoreException;
import com.google.firebase.firestore.Query;
import com.google.firebase.firestore.QueryDocumentSnapshot;
import com.google.firebase.firestore.Source;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sincronización incremental entre Cloud Firestore (fuente de verdad) y SQLite (copia local).
 *
 * Funcionamiento:
 * 1. Cada colección de una junta (juntas/{id}/mensajes, avisos, ...) tiene un cursor guardado en
 *    sync_meta: el mayor actualizado_en recibido del servidor.
 * 2. En cada sincronización solo se piden los documentos con actualizado_en >= cursor - 5 s
 *    (el pequeño solape cubre diferencias de reloj entre escrituras concurrentes; como la clave
 *    primaria evita duplicados, releer unos pocos registros es inofensivo).
 * 3. La primera vez el cursor es 0 y se descarga el historial en páginas de 200 documentos.
 *    El chat es la excepción: descarga solo los últimos 50 mensajes y el usuario carga los
 *    anteriores bajo demanda (paginación).
 * 4. Lo que el usuario crea se guarda antes en SQLite con pendiente = 1 y se sube con
 *    {@link #subirPendientes}. Antes de subir se comprueba en el servidor que el id no exista,
 *    así un reintento nunca duplica ni sobrescribe.
 * 5. Los borrados son lógicos (eliminado = true), por lo que también llegan como cambios.
 *
 * Todos los Listener se invocan en el hilo principal. El acceso a SQLite se hace en un hilo
 * de fondo para no bloquear la interfaz.
 */
public final class SyncManager {

    public static final String MENSAJES = "mensajes";
    public static final String AVISOS = "avisos";
    public static final String PUBLICACIONES = "publicaciones";
    public static final String COMENTARIOS = "comentarios";
    public static final String VOTOS = "votos";
    public static final String EMERGENCIAS = "emergencias";
    public static final String MIEMBROS = "miembros";

    /** Texto que se informa cuando Firestore rechaza la lectura por no pertenecer ya a la junta. */
    public static final String ERROR_SIN_PERMISO =
            "No tienes permiso para acceder a los datos de esta junta.";

    /** Texto que se informa cuando no hay conexión. */
    public static final String ERROR_SIN_CONEXION =
            "Sin conexión: se muestran los datos guardados en el teléfono.";

    private static final int PAGINA = 200;
    private static final int PAGINA_CHAT = 50;
    private static final long SOLAPE_MS = 5000L;

    private static final ExecutorService FONDO = Executors.newSingleThreadExecutor();
    private static final Handler PRINCIPAL = new Handler(Looper.getMainLooper());

    private SyncManager() {
    }

    /** Resultado de una operación de sincronización. */
    public interface Listener {

        /**
         * @param ok      true si la operación terminó sin errores.
         * @param cambios Cantidad de registros procesados (bajados o subidos).
         * @param error   Mensaje para el usuario cuando ok es false.
         */
        void onTerminado(boolean ok, int cambios, String error);
    }

    // ------------------------------------------------------------------
    // API pública
    // ------------------------------------------------------------------

    /**
     * Indica si el dispositivo tiene una red con acceso a Internet.
     *
     * @param context Contexto.
     * @return true si hay conexión validada.
     */
    public static boolean hayConexion(Context context) {
        ConnectivityManager cm = (ConnectivityManager)
                context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        Network red = cm.getActiveNetwork();
        if (red == null) {
            return false;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(red);
        return caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    /**
     * Sincronización completa de una junta: sube lo pendiente y baja las novedades de todas
     * las colecciones (mensajes, avisos, debate, comentarios, votos, emergencias e integrantes).
     *
     * @param context  Contexto.
     * @param juntaId  Junta del usuario autenticado.
     * @param listener Resultado (hilo principal).
     */
    public static void sincronizarJunta(Context context, String juntaId, Listener listener) {
        Context app = context.getApplicationContext();

        if (!hayConexion(app)) {
            responder(listener, false, 0, ERROR_SIN_CONEXION);
            return;
        }

        String[] pasos = {MENSAJES, AVISOS, PUBLICACIONES, COMENTARIOS, VOTOS, EMERGENCIAS, MIEMBROS};

        subirPendientes(app, juntaId, (ok, subidos, error) ->
                ejecutarPasos(app, juntaId, pasos, 0,
                        new int[]{subidos}, new String[]{ok ? null : error}, listener));
    }

    /**
     * Sincroniza una sola colección (lo que necesita cada pantalla al abrirse).
     * Primero sube los pendientes de esa colección y después baja las novedades.
     *
     * @param context   Contexto.
     * @param juntaId   Junta.
     * @param coleccion Una de las constantes MENSAJES, AVISOS, PUBLICACIONES, COMENTARIOS,
     *                  VOTOS, EMERGENCIAS o MIEMBROS.
     * @param listener  Resultado (hilo principal).
     */
    public static void sincronizarColeccion(Context context, String juntaId,
                                            String coleccion, Listener listener) {
        Context app = context.getApplicationContext();

        if (!hayConexion(app)) {
            responder(listener, false, 0, ERROR_SIN_CONEXION);
            return;
        }

        subirPendientes(app, juntaId, coleccion, (ok, subidos, error) ->
                bajarColeccion(app, juntaId, coleccion, (ok2, bajados, error2) ->
                        responder(listener, ok && ok2, subidos + bajados, ok ? error2 : error)));
    }

    /**
     * Sube a Firebase todos los registros creados sin conexión (pendiente = 1), en orden.
     *
     * @param context  Contexto.
     * @param juntaId  Junta.
     * @param listener Resultado (hilo principal).
     */
    public static void subirPendientes(Context context, String juntaId, Listener listener) {
        subirPendientes(context.getApplicationContext(), juntaId, null, listener);
    }

    /**
     * Carga una página de mensajes anteriores a los que ya están en SQLite (paginación del chat).
     * En el listener, cambios == 0 significa que ya no hay mensajes más antiguos.
     *
     * @param context  Contexto.
     * @param juntaId  Junta.
     * @param listener Resultado (hilo principal).
     */
    public static void cargarMensajesAnteriores(Context context, String juntaId, Listener listener) {
        Context app = context.getApplicationContext();
        LocalStore store = LocalStore.get(app);

        if (!hayConexion(app)) {
            responder(listener, false, 0, ERROR_SIN_CONEXION);
            return;
        }

        long masAntiguo = store.mensajeMasAntiguo(juntaId);
        if (masAntiguo == 0L) {
            // todavía no hay historial local: se hace la primera descarga
            bajarColeccion(app, juntaId, MENSAJES, listener);
            return;
        }

        // +1 ms: el servidor guarda microsegundos y aquí solo tenemos milisegundos.
        Timestamp limite = new Timestamp(new Date(masAntiguo + 1));

        Query q = coleccion(juntaId, MENSAJES)
                .whereLessThan("creado_en", limite)
                .orderBy("creado_en", Query.Direction.DESCENDING)
                .limit(PAGINA_CHAT);

        q.get().addOnSuccessListener(snap -> {
            List<DocumentSnapshot> docs = new ArrayList<>(snap.getDocuments());
            FONDO.execute(() -> {
                List<ContentValues> filas = convertir(MENSAJES, juntaId, docs);
                int n = store.guardarRemotos(LocalStore.T_MENSAJES, filas);
                // se descartan los que ya existían (el límite superpone 1 ms)
                int nuevos = Math.max(0, n - 1);
                if (docs.size() < PAGINA_CHAT) {
                    store.guardarMeta(juntaId + ":mensajes:inicio_alcanzado", "1");
                }
                responder(listener, true, nuevos, null);
            });
        }).addOnFailureListener(e -> responder(listener, false, 0, mensajeError(e)));
    }

    /**
     * Indica si el historial local del chat ya llega hasta el primer mensaje de la junta.
     */
    public static boolean historialCompleto(Context context, String juntaId) {
        return "1".equals(LocalStore.get(context)
                .meta(juntaId + ":mensajes:inicio_alcanzado"));
    }

    // ------------------------------------------------------------------
    // Descarga (Firebase -> SQLite)
    // ------------------------------------------------------------------

    private static void ejecutarPasos(Context app, String juntaId, String[] pasos, int indice,
                                      int[] total, String[] error, Listener listener) {
        if (indice >= pasos.length) {
            responder(listener, error[0] == null, total[0], error[0]);
            return;
        }

        bajarColeccion(app, juntaId, pasos[indice], (ok, cambios, err) -> {
            total[0] += cambios;
            if (!ok && error[0] == null) {
                error[0] = err;
            }
            ejecutarPasos(app, juntaId, pasos, indice + 1, total, error, listener);
        });
    }

    private static void bajarColeccion(Context app, String juntaId, String col, Listener listener) {
        LocalStore store = LocalStore.get(app);

        if (MIEMBROS.equals(col)) {
            bajarMiembros(store, juntaId, listener);
            return;
        }

        long cursor = store.metaLong(LocalStore.claveCursor(juntaId, col), 0L);

        // Chat: la primera vez solo se bajan los últimos mensajes (paginación).
        if (MENSAJES.equals(col) && cursor == 0L) {
            primeraCargaChat(store, juntaId, listener);
            return;
        }

        CollectionReference ref = coleccion(juntaId, col);
        Query q;
        if (cursor > 0L) {
            Timestamp desde = new Timestamp(new Date(Math.max(0L, cursor - SOLAPE_MS)));
            q = ref.whereGreaterThanOrEqualTo("actualizado_en", desde).orderBy("actualizado_en");
        } else {
            q = ref.orderBy("actualizado_en");
        }

        bajarPagina(store, juntaId, col, q, null, cursor, 0, listener);
    }

    private static void bajarPagina(LocalStore store, String juntaId, String col, Query base,
                                    DocumentSnapshot ultimo, long cursorMax, int acumulado,
                                    Listener listener) {
        Query pagina = ultimo == null ? base.limit(PAGINA) : base.startAfter(ultimo).limit(PAGINA);

        pagina.get().addOnSuccessListener(snap -> {
            List<DocumentSnapshot> docs = new ArrayList<>(snap.getDocuments());

            FONDO.execute(() -> {
                int n = store.guardarRemotos(tabla(col), convertir(col, juntaId, docs));
                long nuevoCursor = Math.max(cursorMax, maxActualizado(docs));
                int total = acumulado + n;

                if (docs.size() == PAGINA) {
                    DocumentSnapshot ult = docs.get(docs.size() - 1);
                    PRINCIPAL.post(() -> bajarPagina(
                            store, juntaId, col, base, ult, nuevoCursor, total, listener));
                    return;
                }

                if (nuevoCursor > 0L) {
                    store.guardarMeta(LocalStore.claveCursor(juntaId, col),
                            String.valueOf(nuevoCursor));
                }
                responder(listener, true, total, null);
            });
        }).addOnFailureListener(e -> responder(listener, false, acumulado, mensajeError(e)));
    }

    private static void primeraCargaChat(LocalStore store, String juntaId, Listener listener) {
        Query q = coleccion(juntaId, MENSAJES)
                .orderBy("creado_en", Query.Direction.DESCENDING)
                .limit(PAGINA_CHAT);

        q.get().addOnSuccessListener(snap -> {
            List<DocumentSnapshot> docs = new ArrayList<>(snap.getDocuments());
            FONDO.execute(() -> {
                int n = store.guardarRemotos(LocalStore.T_MENSAJES,
                        convertir(MENSAJES, juntaId, docs));
                long cursor = maxActualizado(docs);
                if (cursor > 0L) {
                    store.guardarMeta(LocalStore.claveCursor(juntaId, MENSAJES),
                            String.valueOf(cursor));
                }
                if (docs.size() < PAGINA_CHAT) {
                    store.guardarMeta(juntaId + ":mensajes:inicio_alcanzado", "1");
                }
                responder(listener, true, n, null);
            });
        }).addOnFailureListener(e -> responder(listener, false, 0, mensajeError(e)));
    }

    private static void bajarMiembros(LocalStore store, String juntaId, Listener listener) {
        coleccion(juntaId, MIEMBROS).get().addOnSuccessListener(snap -> {
            List<DocumentSnapshot> docs = new ArrayList<>(snap.getDocuments());
            FONDO.execute(() -> {
                List<ContentValues> filas = new ArrayList<>();
                for (DocumentSnapshot d : docs) {
                    String nombre = d.getString("nombre");
                    String rol = d.getString("rol");
                    if (nombre == null || rol == null) {
                        continue;
                    }
                    ContentValues v = new ContentValues();
                    v.put("junta_id", juntaId);
                    v.put("usuario_id", d.getId());
                    v.put("nombre", nombre);
                    v.put("rol", rol);
                    v.put("desde", millis(d.getTimestamp("desde"), 0L));
                    v.put("actualizado_en", System.currentTimeMillis());
                    filas.add(v);
                }
                store.reemplazarMiembros(juntaId, filas);
                responder(listener, true, filas.size(), null);
            });
        }).addOnFailureListener(e -> responder(listener, false, 0, mensajeError(e)));
    }

    // ------------------------------------------------------------------
    // Subida (SQLite -> Firebase)
    // ------------------------------------------------------------------

    /** Registro pendiente de envío. */
    private static final class Pendiente {
        final String col;
        final ContentValues fila;

        Pendiente(String col, ContentValues fila) {
            this.col = col;
            this.fila = fila;
        }
    }

    private static void subirPendientes(Context app, String juntaId, String soloColeccion,
                                        Listener listener) {
        LocalStore store = LocalStore.get(app);

        if (store.contarPendientes(juntaId) == 0 || !hayConexion(app)) {
            responder(listener, true, 0, null);
            return;
        }

        ArrayDeque<Pendiente> cola = new ArrayDeque<>();
        String[] orden = {MENSAJES, AVISOS, PUBLICACIONES, COMENTARIOS, VOTOS};

        for (String col : orden) {
            if (soloColeccion != null && !soloColeccion.equals(col)) {
                continue;
            }
            for (ContentValues fila : store.pendientes(tabla(col), juntaId)) {
                cola.add(new Pendiente(col, fila));
            }
        }

        subirSiguiente(app, store, juntaId, cola, new int[]{0}, listener);
    }

    private static void subirSiguiente(Context app, LocalStore store, String juntaId,
                                       ArrayDeque<Pendiente> cola, int[] subidos,
                                       Listener listener) {
        Pendiente p = cola.poll();
        if (p == null) {
            responder(listener, true, subidos[0], null);
            return;
        }

        String id = p.fila.getAsString("id");
        DocumentReference ref = coleccion(juntaId, p.col).document(id);

        // Se consulta al servidor (no a la caché) para saber si ya se había enviado antes.
        ref.get(Source.SERVER).addOnSuccessListener(existente -> {
            if (existente.exists()) {
                FONDO.execute(() -> {
                    store.marcarPendiente(tabla(p.col), id, LocalStore.SINCRONIZADO);
                    PRINCIPAL.post(() -> subirSiguiente(app, store, juntaId, cola, subidos, listener));
                });
                return;
            }

            ref.set(aRemoto(p.col, p.fila)).addOnSuccessListener(v ->
                    FONDO.execute(() -> {
                        store.marcarPendiente(tabla(p.col), id, LocalStore.SINCRONIZADO);
                        subidos[0]++;
                        PRINCIPAL.post(() ->
                                subirSiguiente(app, store, juntaId, cola, subidos, listener));
                    })
            ).addOnFailureListener(e -> alFallarSubida(
                    app, store, juntaId, cola, subidos, p, id, e, listener));

        }).addOnFailureListener(e -> alFallarSubida(
                app, store, juntaId, cola, subidos, p, id, e, listener));
    }

    private static void alFallarSubida(Context app, LocalStore store, String juntaId,
                                       ArrayDeque<Pendiente> cola, int[] subidos, Pendiente p,
                                       String id, Exception e, Listener listener) {
        if (esPermisoDenegado(e)) {
            // El servidor rechazó este registro (p. ej. encuesta cerrada o ya no es miembro).
            // Se marca como rechazado y se continúa con los demás.
            FONDO.execute(() -> {
                store.marcarPendiente(tabla(p.col), id, LocalStore.RECHAZADO);
                PRINCIPAL.post(() -> subirSiguiente(app, store, juntaId, cola, subidos, listener));
            });
            return;
        }

        // Error de red u otro: se conserva el estado pendiente y se detiene la cola
        // para no alterar el orden de envío. Se reintentará en la próxima sincronización.
        responder(listener, false, subidos[0], mensajeError(e));
    }

    // ------------------------------------------------------------------
    // Conversión documento <-> fila
    // ------------------------------------------------------------------

    private static List<ContentValues> convertir(String col, String juntaId,
                                                 List<DocumentSnapshot> docs) {
        List<ContentValues> filas = new ArrayList<>();
        for (DocumentSnapshot d : docs) {
            ContentValues v = aLocal(col, juntaId, d);
            if (v != null) {
                filas.add(v);
            }
        }
        return filas;
    }

    /** Convierte un documento de Firestore en una fila SQLite; null si está incompleto. */
    private static ContentValues aLocal(String col, String juntaId, DocumentSnapshot d) {
        long ahora = System.currentTimeMillis();
        long creado = millis(d.getTimestamp("creado_en"), ahora);
        long actualizado = millis(d.getTimestamp("actualizado_en"), creado);

        ContentValues v = new ContentValues();
        v.put("id", d.getId());
        v.put("junta_id", juntaId);
        v.put("creado_en", creado);
        v.put("actualizado_en", actualizado);

        switch (col) {
            case MENSAJES:
                if (d.getString("autor_id") == null || d.getString("texto") == null) {
                    return null;
                }
                v.put("autor_id", d.getString("autor_id"));
                v.put("autor_nombre", d.getString("autor_nombre"));
                v.put("texto", d.getString("texto"));
                return v;

            case AVISOS:
                if (d.getString("autor_id") == null || d.getString("titulo") == null
                        || d.getString("contenido") == null) {
                    return null;
                }
                v.put("autor_id", d.getString("autor_id"));
                v.put("autor_nombre", d.getString("autor_nombre"));
                v.put("titulo", d.getString("titulo"));
                v.put("contenido", d.getString("contenido"));
                v.put("destacado", booleano(d, "destacado"));
                v.put("eliminado", booleano(d, "eliminado"));
                return v;

            case PUBLICACIONES:
                if (d.getString("autor_id") == null || d.getString("titulo") == null
                        || d.getString("tipo") == null) {
                    return null;
                }
                v.put("tipo", d.getString("tipo"));
                v.put("autor_id", d.getString("autor_id"));
                v.put("autor_nombre", d.getString("autor_nombre"));
                v.put("titulo", d.getString("titulo"));
                v.put("contenido", d.getString("contenido"));
                v.put("opciones_json", opcionesAJson(d.get("opciones")));
                Timestamp cierre = d.getTimestamp("cierre_en");
                if (cierre == null) {
                    v.putNull("cierre_en");
                } else {
                    v.put("cierre_en", cierre.toDate().getTime());
                }
                v.put("eliminado", booleano(d, "eliminado"));
                return v;

            case COMENTARIOS:
                if (d.getString("autor_id") == null || d.getString("texto") == null
                        || d.getString("publicacion_id") == null) {
                    return null;
                }
                v.put("publicacion_id", d.getString("publicacion_id"));
                v.put("padre_id", d.getString("padre_id"));
                v.put("autor_id", d.getString("autor_id"));
                v.put("autor_nombre", d.getString("autor_nombre"));
                v.put("texto", d.getString("texto"));
                v.put("eliminado", booleano(d, "eliminado"));
                return v;

            case VOTOS:
                if (d.getString("publicacion_id") == null || d.getString("usuario_id") == null
                        || d.getString("opcion_id") == null) {
                    return null;
                }
                v.put("publicacion_id", d.getString("publicacion_id"));
                v.put("usuario_id", d.getString("usuario_id"));
                v.put("usuario_nombre", d.getString("usuario_nombre"));
                v.put("opcion_id", d.getString("opcion_id"));
                return v;

            case EMERGENCIAS:
                if (d.getString("autor_id") == null || d.getString("estado") == null) {
                    return null;
                }
                v.put("autor_id", d.getString("autor_id"));
                v.put("autor_nombre", d.getString("autor_nombre"));
                Double lat = d.getDouble("lat");
                Double lng = d.getDouble("lng");
                if (lat == null) {
                    v.putNull("lat");
                } else {
                    v.put("lat", lat);
                }
                if (lng == null) {
                    v.putNull("lng");
                } else {
                    v.put("lng", lng);
                }
                String precision = d.getString("precision");
                v.put("precision", precision == null ? "sin_ubicacion" : precision);
                v.put("estado", d.getString("estado"));
                v.put("resuelta_por", d.getString("resuelta_por"));
                return v;

            default:
                return null;
        }
    }

    /** Convierte una fila local pendiente en el mapa que se escribe en Firestore. */
    private static Map<String, Object> aRemoto(String col, ContentValues f) {
        Map<String, Object> m = new HashMap<>();

        switch (col) {
            case MENSAJES:
                m.put("autor_id", f.getAsString("autor_id"));
                m.put("autor_nombre", f.getAsString("autor_nombre"));
                m.put("texto", f.getAsString("texto"));
                break;

            case AVISOS:
                m.put("autor_id", f.getAsString("autor_id"));
                m.put("autor_nombre", f.getAsString("autor_nombre"));
                m.put("titulo", f.getAsString("titulo"));
                m.put("contenido", f.getAsString("contenido"));
                m.put("destacado", f.getAsLong("destacado") == 1L);
                m.put("eliminado", false);
                break;

            case PUBLICACIONES:
                m.put("tipo", f.getAsString("tipo"));
                m.put("autor_id", f.getAsString("autor_id"));
                m.put("autor_nombre", f.getAsString("autor_nombre"));
                m.put("titulo", f.getAsString("titulo"));
                m.put("contenido", f.getAsString("contenido") == null
                        ? "" : f.getAsString("contenido"));
                m.put("opciones", "encuesta".equals(f.getAsString("tipo"))
                        ? jsonAOpciones(f.getAsString("opciones_json")) : null);
                m.put("cierre_en", f.getAsLong("cierre_en") == null
                        ? null : new Timestamp(new Date(f.getAsLong("cierre_en"))));
                m.put("eliminado", false);
                break;

            case COMENTARIOS:
                m.put("publicacion_id", f.getAsString("publicacion_id"));
                m.put("padre_id", f.getAsString("padre_id"));
                m.put("autor_id", f.getAsString("autor_id"));
                m.put("autor_nombre", f.getAsString("autor_nombre"));
                m.put("texto", f.getAsString("texto"));
                m.put("eliminado", false);
                break;

            case VOTOS:
                m.put("publicacion_id", f.getAsString("publicacion_id"));
                m.put("usuario_id", f.getAsString("usuario_id"));
                m.put("usuario_nombre", f.getAsString("usuario_nombre"));
                m.put("opcion_id", f.getAsString("opcion_id"));
                break;

            default:
                break;
        }

        // Las reglas exigen que ambas marcas sean la hora del servidor.
        m.put("creado_en", FieldValue.serverTimestamp());
        m.put("actualizado_en", FieldValue.serverTimestamp());
        return m;
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    private static CollectionReference coleccion(String juntaId, String col) {
        return FirebaseFirestore.getInstance()
                .collection("juntas").document(juntaId).collection(col);
    }

    private static String tabla(String col) {
        switch (col) {
            case MENSAJES:
                return LocalStore.T_MENSAJES;
            case AVISOS:
                return LocalStore.T_AVISOS;
            case PUBLICACIONES:
                return LocalStore.T_PUBLICACIONES;
            case COMENTARIOS:
                return LocalStore.T_COMENTARIOS;
            case VOTOS:
                return LocalStore.T_VOTOS;
            case EMERGENCIAS:
                return LocalStore.T_EMERGENCIAS;
            case MIEMBROS:
                return LocalStore.T_MIEMBROS;
            default:
                throw new IllegalArgumentException("Colección desconocida: " + col);
        }
    }

    private static long millis(Timestamp t, long porDefecto) {
        return t == null ? porDefecto : t.toDate().getTime();
    }

    private static int booleano(DocumentSnapshot d, String campo) {
        Boolean b = d.getBoolean(campo);
        return b != null && b ? 1 : 0;
    }

    /** Mayor actualizado_en confirmado por el servidor entre los documentos (0 si ninguno). */
    private static long maxActualizado(List<DocumentSnapshot> docs) {
        long max = 0L;
        for (DocumentSnapshot d : docs) {
            Timestamp t = d.getTimestamp("actualizado_en");
            if (t != null) {
                max = Math.max(max, t.toDate().getTime());
            }
        }
        return max;
    }

    /** Lista [{id, texto}] de Firestore -> texto JSON para SQLite (null si no es una encuesta). */
    private static String opcionesAJson(Object crudo) {
        if (!(crudo instanceof List)) {
            return null;
        }
        JSONArray arreglo = new JSONArray();
        try {
            for (Object elemento : (List<?>) crudo) {
                if (elemento instanceof Map) {
                    Map<?, ?> mapa = (Map<?, ?>) elemento;
                    JSONObject o = new JSONObject();
                    o.put("id", String.valueOf(mapa.get("id")));
                    o.put("texto", String.valueOf(mapa.get("texto")));
                    arreglo.put(o);
                }
            }
        } catch (JSONException e) {
            return null;
        }
        return arreglo.toString();
    }

    /** Texto JSON de SQLite -> lista [{id, texto}] para Firestore. */
    private static List<Map<String, Object>> jsonAOpciones(String json) {
        List<Map<String, Object>> lista = new ArrayList<>();
        if (json == null) {
            return lista;
        }
        try {
            JSONArray arreglo = new JSONArray(json);
            for (int i = 0; i < arreglo.length(); i++) {
                JSONObject o = arreglo.getJSONObject(i);
                Map<String, Object> m = new HashMap<>();
                m.put("id", o.getString("id"));
                m.put("texto", o.getString("texto"));
                lista.add(m);
            }
        } catch (JSONException e) {
            return new ArrayList<>();
        }
        return lista;
    }

    private static boolean esPermisoDenegado(Exception e) {
        return e instanceof FirebaseFirestoreException
                && ((FirebaseFirestoreException) e).getCode()
                == FirebaseFirestoreException.Code.PERMISSION_DENIED;
    }

    private static String mensajeError(Exception e) {
        if (esPermisoDenegado(e)) {
            return ERROR_SIN_PERMISO;
        }
        if (e instanceof FirebaseFirestoreException
                && ((FirebaseFirestoreException) e).getCode()
                == FirebaseFirestoreException.Code.UNAVAILABLE) {
            return ERROR_SIN_CONEXION;
        }
        String detalle = e.getMessage();
        return detalle == null ? "No se pudo sincronizar." : "No se pudo sincronizar: " + detalle;
    }

    private static void responder(Listener l, boolean ok, int cambios, String error) {
        if (l == null) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            l.onTerminado(ok, cambios, error);
        } else {
            PRINCIPAL.post(() -> l.onTerminado(ok, cambios, error));
        }
    }
}
