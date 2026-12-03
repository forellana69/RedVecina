package com.example.myapp;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Acceso a las tablas SQLite de contenido comunitario (mensajes, avisos, debate, emergencias...).
 * Complementa a {@link RedVecinaDBHelper}: ese helper crea y versiona el esquema y esta clase
 * ofrece las consultas, inserciones y limpiezas que usan las pantallas y el sincronizador.
 *
 * Reglas de diseño:
 * - Firebase es la fuente de verdad: lo que llega del servidor reemplaza a la fila local.
 * - Los registros creados sin conexión se guardan con pendiente = 1 hasta que se suben.
 * - Los borrados son lógicos (eliminado = 1) para poder sincronizarlos.
 *
 * Las filas se devuelven como {@link ContentValues}, igual que ya hace
 * {@link RedVecinaDBHelper#obtenerPerfil(String)}.
 */
public final class LocalStore {

    public static final String T_MENSAJES = "mensajes_local";
    public static final String T_AVISOS = "avisos_local";
    public static final String T_PUBLICACIONES = "publicaciones_local";
    public static final String T_COMENTARIOS = "comentarios_local";
    public static final String T_VOTOS = "votos_local";
    public static final String T_EMERGENCIAS = "emergencias_local";
    public static final String T_MIEMBROS = "miembros_local";
    public static final String T_SOLICITUDES = "solicitudes_local";

    /** Valores de la columna pendiente. */
    public static final int SINCRONIZADO = 0;
    public static final int POR_ENVIAR = 1;
    public static final int RECHAZADO = 2;

    /** Tablas de contenido que se vacían al cambiar de junta o de usuario. */
    private static final String[] TABLAS_COMUNIDAD = {
            T_MENSAJES, T_AVISOS, T_PUBLICACIONES, T_COMENTARIOS,
            T_VOTOS, T_EMERGENCIAS, T_MIEMBROS, T_SOLICITUDES
    };

    /** Tablas cuyas filas pueden quedar pendientes de envío. */
    private static final Set<String> CON_PENDIENTE = new HashSet<>(Arrays.asList(
            T_MENSAJES, T_AVISOS, T_PUBLICACIONES, T_COMENTARIOS, T_VOTOS));

    private static LocalStore instancia;

    private final RedVecinaDBHelper helper;

    private LocalStore(Context context) {
        helper = new RedVecinaDBHelper(context.getApplicationContext());
    }

    /**
     * Devuelve la instancia única (una sola conexión SQLite compartida).
     *
     * @param context Cualquier contexto; se usa el de aplicación.
     * @return Almacén local.
     */
    public static synchronized LocalStore get(Context context) {
        if (instancia == null) {
            instancia = new LocalStore(context);
        }
        return instancia;
    }

    /** Genera un identificador único para un registro creado en el dispositivo. */
    public static String nuevoId() {
        return UUID.randomUUID().toString();
    }

    // ------------------------------------------------------------------
    // Metadatos de sincronización
    // ------------------------------------------------------------------

    /**
     * Lee un metadato de sincronización (cursores, marcas de historial, propietario del dispositivo).
     *
     * @param clave Nombre del metadato.
     * @return Valor guardado o null.
     */
    public String meta(String clave) {
        SQLiteDatabase db = helper.getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT valor FROM sync_meta WHERE clave = ?", new String[]{clave})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    /** Lee un metadato numérico; devuelve {@code porDefecto} si no existe o no es un número. */
    public long metaLong(String clave, long porDefecto) {
        String valor = meta(clave);
        if (valor == null) {
            return porDefecto;
        }
        try {
            return Long.parseLong(valor);
        } catch (NumberFormatException e) {
            return porDefecto;
        }
    }

    /** Crea o actualiza un metadato de sincronización. */
    public void guardarMeta(String clave, String valor) {
        ContentValues v = new ContentValues();
        v.put("clave", clave);
        v.put("valor", valor);
        helper.getWritableDatabase().insertWithOnConflict(
                "sync_meta", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Clave de metadato: cursor de sincronización de una colección de una junta. */
    public static String claveCursor(String juntaId, String coleccion) {
        return juntaId + ":" + coleccion + ":cursor";
    }

    // ------------------------------------------------------------------
    // Propietario del dispositivo y limpieza
    // ------------------------------------------------------------------

    /**
     * Garantiza que los datos locales pertenecen al usuario autenticado. Si el último usuario
     * que sincronizó en este dispositivo es otro, se borran todos los datos comunitarios
     * antes de continuar para que nadie vea información privada de otra cuenta.
     *
     * @param usuarioId UID del usuario que ha iniciado sesión.
     */
    public void asegurarPropietario(String usuarioId) {
        String actual = meta("propietario_uid");

        if (actual != null && !actual.equals(usuarioId)) {
            limpiarTodo();
            actual = null;
        }

        if (actual == null) {
            guardarMeta("propietario_uid", usuarioId);
        }
    }

    /**
     *
     * @param juntaId Identificador de la junta.
     */
    public void limpiarJunta(String juntaId) {
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            for (String tabla : TABLAS_COMUNIDAD) {
                db.delete(tabla, "junta_id = ?", new String[]{juntaId});
            }
            db.delete("junta_local", "junta_id = ?", new String[]{juntaId});
            db.delete("sync_meta", "clave LIKE ?", new String[]{juntaId + ":%"});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /**
     * No toca perfil_local (la sesión y el perfil se gestionan aparte).
     */
    public void limpiarTodo() {
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            for (String tabla : TABLAS_COMUNIDAD) {
                db.delete(tabla, null, null);
            }
            db.delete("junta_local", null, null);
            db.delete("sync_meta", null, null);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // ------------------------------------------------------------------
    // Junta actual del usuario
    // ------------------------------------------------------------------

    /** Guarda la junta a la que pertenece el usuario (una sola por usuario). */
    public void guardarJunta(String usuarioId, String juntaId, String nombre,
                             String direccion, String administradorId) {
        ContentValues v = new ContentValues();
        v.put("usuario_id", usuarioId);
        v.put("junta_id", juntaId);
        v.put("nombre", nombre);
        v.put("direccion", direccion);
        v.put("administrador_id", administradorId);
        v.put("actualizado_en", System.currentTimeMillis());
        helper.getWritableDatabase().insertWithOnConflict(
                "junta_local", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Devuelve la junta guardada del usuario o null si no pertenece a ninguna. */
    public ContentValues obtenerJunta(String usuarioId) {
        List<ContentValues> filas = consultar(
                "SELECT * FROM junta_local WHERE usuario_id = ?", usuarioId);
        return filas.isEmpty() ? null : filas.get(0);
    }

    /** Elimina el registro local de la junta del usuario. */
    public void eliminarJunta(String usuarioId) {
        helper.getWritableDatabase().delete(
                "junta_local", "usuario_id = ?", new String[]{usuarioId});
    }

    // ------------------------------------------------------------------
    // Escritura genérica
    // ------------------------------------------------------------------

    /**
     * Inserta o reemplaza filas recibidas de Firebase en una sola transacción.
     * La clave primaria evita duplicados, y lo remoto siempre prevalece sobre lo local.
     *
     * @param tabla Tabla destino (una de las constantes T_*).
     * @param filas Filas ya convertidas.
     * @return Cantidad de filas procesadas.
     */
    public int guardarRemotos(String tabla, List<ContentValues> filas) {
        validar(tabla);
        if (filas.isEmpty()) {
            return 0;
        }

        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            for (ContentValues v : filas) {
                if (CON_PENDIENTE.contains(tabla)) {
                    v.put("pendiente", SINCRONIZADO);
                }
                db.insertWithOnConflict(tabla, null, v, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return filas.size();
    }

    /**
     * Guarda un registro creado en este dispositivo, marcado para enviarlo a Firebase.
     * El registro ya es visible en pantalla aunque no haya conexión.
     *
     * @param tabla Tabla destino con columna pendiente.
     * @param fila  Valores del registro (debe incluir id y junta_id).
     */
    public void insertarPendiente(String tabla, ContentValues fila) {
        validar(tabla);
        if (!CON_PENDIENTE.contains(tabla)) {
            throw new IllegalArgumentException("La tabla no admite pendientes: " + tabla);
        }
        fila.put("pendiente", POR_ENVIAR);
        helper.getWritableDatabase().insertWithOnConflict(
                tabla, null, fila, SQLiteDatabase.CONFLICT_IGNORE);
    }

    /** Cambia el estado de envío de un registro (0 sincronizado, 1 por enviar, 2 rechazado). */
    public void marcarPendiente(String tabla, String id, int estado) {
        validar(tabla);
        ContentValues v = new ContentValues();
        v.put("pendiente", estado);
        helper.getWritableDatabase().update(tabla, v, "id = ?", new String[]{id});
    }

    /**
     * Sustituye por completo la lista de integrantes de una junta (colección pequeña que no
     * tiene marca de modificación, por lo que se refresca completa en una transacción).
     */
    public void reemplazarMiembros(String juntaId, List<ContentValues> filas) {
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete(T_MIEMBROS, "junta_id = ?", new String[]{juntaId});
            for (ContentValues v : filas) {
                db.insertWithOnConflict(T_MIEMBROS, null, v, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    /** Sustituye las solicitudes de ingreso locales de una junta (vista del administrador). */
    public void reemplazarSolicitudes(String juntaId, List<ContentValues> filas) {
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete(T_SOLICITUDES, "junta_id = ?", new String[]{juntaId});
            for (ContentValues v : filas) {
                db.insertWithOnConflict(T_SOLICITUDES, null, v, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // ------------------------------------------------------------------
    // Consultas para las pantallas
    // ------------------------------------------------------------------

    /**
     * Últimos mensajes de la junta en orden cronológico ascendente.
     *
     * @param juntaId Junta.
     * @param limite  Cantidad máxima (los más recientes).
     */
    public List<ContentValues> mensajes(String juntaId, int limite) {
        return consultar(
                "SELECT * FROM (SELECT * FROM mensajes_local WHERE junta_id = ? "
                        + "ORDER BY creado_en DESC LIMIT " + limite + ") ORDER BY creado_en ASC",
                juntaId);
    }

    /** Marca de tiempo (ms) del mensaje más antiguo guardado, o 0 si no hay ninguno. */
    public long mensajeMasAntiguo(String juntaId) {
        SQLiteDatabase db = helper.getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT MIN(creado_en) FROM mensajes_local WHERE junta_id = ?",
                new String[]{juntaId})) {
            return c.moveToFirst() && !c.isNull(0) ? c.getLong(0) : 0L;
        }
    }

    /** Avisos visibles: primero los destacados y luego por fecha descendente. */
    public List<ContentValues> avisos(String juntaId) {
        return consultar(
                "SELECT * FROM avisos_local WHERE junta_id = ? AND eliminado = 0 "
                        + "ORDER BY destacado DESC, creado_en DESC", juntaId);
    }

    /** Avisos publicados por un usuario. */
    public List<ContentValues> avisosDeUsuario(String juntaId, String usuarioId) {
        return consultar(
                "SELECT * FROM avisos_local WHERE junta_id = ? AND autor_id = ? "
                        + "AND eliminado = 0 ORDER BY creado_en DESC", juntaId, usuarioId);
    }

    /** Publicaciones y encuestas de debate, las más recientes primero. */
    public List<ContentValues> publicaciones(String juntaId) {
        return consultar(
                "SELECT * FROM publicaciones_local WHERE junta_id = ? AND eliminado = 0 "
                        + "ORDER BY creado_en DESC", juntaId);
    }

    /** Publicaciones creadas por un usuario. */
    public List<ContentValues> publicacionesDeUsuario(String juntaId, String usuarioId) {
        return consultar(
                "SELECT * FROM publicaciones_local WHERE junta_id = ? AND autor_id = ? "
                        + "AND eliminado = 0 ORDER BY creado_en DESC", juntaId, usuarioId);
    }

    /** Una publicación concreta o null. */
    public ContentValues publicacion(String publicacionId) {
        List<ContentValues> filas = consultar(
                "SELECT * FROM publicaciones_local WHERE id = ?", publicacionId);
        return filas.isEmpty() ? null : filas.get(0);
    }

    /** Comentarios (y respuestas) de una publicación en orden cronológico. */
    public List<ContentValues> comentarios(String publicacionId) {
        return consultar(
                "SELECT * FROM comentarios_local WHERE publicacion_id = ? AND eliminado = 0 "
                        + "ORDER BY creado_en ASC", publicacionId);
    }

    /** Comentarios escritos por un usuario en la junta. */
    public List<ContentValues> comentariosDeUsuario(String juntaId, String usuarioId) {
        return consultar(
                "SELECT * FROM comentarios_local WHERE junta_id = ? AND autor_id = ? "
                        + "AND eliminado = 0 ORDER BY creado_en DESC", juntaId, usuarioId);
    }

    /** Cantidad de comentarios visibles de una publicación. */
    public int contarComentarios(String publicacionId) {
        SQLiteDatabase db = helper.getReadableDatabase();
        try (Cursor c = db.rawQuery(
                "SELECT COUNT(*) FROM comentarios_local WHERE publicacion_id = ? AND eliminado = 0",
                new String[]{publicacionId})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    /** Todos los votos de una encuesta (para calcular resultados). */
    public List<ContentValues> votos(String publicacionId) {
        return consultar("SELECT * FROM votos_local WHERE publicacion_id = ?", publicacionId);
    }

    /** Voto del usuario en una encuesta (puede estar pendiente de envío) o null. */
    public ContentValues votoDeUsuario(String publicacionId, String usuarioId) {
        List<ContentValues> filas = consultar(
                "SELECT * FROM votos_local WHERE publicacion_id = ? AND usuario_id = ?",
                publicacionId, usuarioId);
        return filas.isEmpty() ? null : filas.get(0);
    }

    /** Integrantes de la junta: primero el administrador, luego por nombre. */
    public List<ContentValues> miembros(String juntaId) {
        return consultar(
                "SELECT * FROM miembros_local WHERE junta_id = ? "
                        + "ORDER BY (rol = 'administrador') DESC, nombre COLLATE NOCASE ASC",
                juntaId);
    }

    /** Emergencias de la junta, las más recientes primero. */
    public List<ContentValues> emergencias(String juntaId) {
        return consultar(
                "SELECT * FROM emergencias_local WHERE junta_id = ? ORDER BY creado_en DESC",
                juntaId);
    }

    /** Una emergencia concreta o null. */
    public ContentValues emergencia(String emergenciaId) {
        List<ContentValues> filas = consultar(
                "SELECT * FROM emergencias_local WHERE id = ?", emergenciaId);
        return filas.isEmpty() ? null : filas.get(0);
    }

    /** Solicitudes de ingreso guardadas localmente para una junta (vista del administrador). */
    public List<ContentValues> solicitudes(String juntaId) {
        return consultar(
                "SELECT * FROM solicitudes_local WHERE junta_id = ? ORDER BY solicitada_en DESC",
                juntaId);
    }

    /**
     * Registros de una tabla que esperan ser enviados a Firebase, en orden de creación.
     *
     * @param tabla   Tabla con columna pendiente.
     * @param juntaId Junta propietaria.
     */
    public List<ContentValues> pendientes(String tabla, String juntaId) {
        validar(tabla);
        if (!CON_PENDIENTE.contains(tabla)) {
            return new ArrayList<>();
        }
        return consultar(
                "SELECT * FROM " + tabla + " WHERE junta_id = ? AND pendiente = 1 "
                        + "ORDER BY creado_en ASC", juntaId);
    }

    /** Cantidad total de registros por enviar de una junta (para avisar al usuario). */
    public int contarPendientes(String juntaId) {
        int total = 0;
        for (String tabla : CON_PENDIENTE) {
            SQLiteDatabase db = helper.getReadableDatabase();
            try (Cursor c = db.rawQuery(
                    "SELECT COUNT(*) FROM " + tabla + " WHERE junta_id = ? AND pendiente = 1",
                    new String[]{juntaId})) {
                if (c.moveToFirst()) {
                    total += c.getInt(0);
                }
            }
        }
        return total;
    }

    // ------------------------------------------------------------------
    // Utilidades internas
    // ------------------------------------------------------------------

    private List<ContentValues> consultar(String sql, String... argumentos) {
        List<ContentValues> filas = new ArrayList<>();
        SQLiteDatabase db = helper.getReadableDatabase();

        try (Cursor c = db.rawQuery(sql, argumentos)) {
            while (c.moveToNext()) {
                ContentValues v = new ContentValues();
                for (int i = 0; i < c.getColumnCount(); i++) {
                    String nombre = c.getColumnName(i);
                    switch (c.getType(i)) {
                        case Cursor.FIELD_TYPE_NULL:
                            v.putNull(nombre);
                            break;
                        case Cursor.FIELD_TYPE_INTEGER:
                            v.put(nombre, c.getLong(i));
                            break;
                        case Cursor.FIELD_TYPE_FLOAT:
                            v.put(nombre, c.getDouble(i));
                            break;
                        default:
                            v.put(nombre, c.getString(i));
                            break;
                    }
                }
                filas.add(v);
            }
        }
        return filas;
    }

    private static void validar(String tabla) {
        for (String permitida : TABLAS_COMUNIDAD) {
            if (permitida.equals(tabla)) {
                return;
            }
        }
        throw new IllegalArgumentException("Tabla no permitida: " + tabla);
    }
}
