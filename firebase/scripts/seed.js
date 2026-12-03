const fs = require('fs');
const path = require('path');
const admin = require('firebase-admin');

const PROJECT_ID = 'redvecina-16b89';
const DATA_DIR = path.join(__dirname, '..', 'datos-iniciales');

const PASSWORD = process.env.SEED_PASSWORD;
if (!process.env.GOOGLE_APPLICATION_CREDENTIALS) {
  console.error('Falta la variable GOOGLE_APPLICATION_CREDENTIALS (ruta al JSON de la cuenta de servicio).');
  process.exit(1);
}
if (!PASSWORD || PASSWORD.length < 6) {
  console.error('Define SEED_PASSWORD con al menos 6 caracteres (clave de los usuarios de prueba).');
  process.exit(1);
}

admin.initializeApp({ credential: admin.credential.applicationDefault(), projectId: PROJECT_ID });
const auth = admin.auth();
const db = admin.firestore();

const leer = (archivo) =>
  JSON.parse(fs.readFileSync(path.join(DATA_DIR, archivo), 'utf8'));

const aTimestamp = (iso) => admin.firestore.Timestamp.fromDate(new Date(iso));

async function crearUsuariosAuth() {
  for (const u of leer('usuarios_auth.json')) {
    try {
      await auth.getUser(u.uid);
      await auth.updateUser(u.uid, { email: u.email, displayName: u.displayName, password: PASSWORD });
      console.log(`Auth actualizado: ${u.email}`);
    } catch (e) {
      if (e.code !== 'auth/user-not-found') throw e;
      await auth.createUser({
        uid: u.uid, email: u.email, displayName: u.displayName,
        password: PASSWORD, emailVerified: true,
      });
      console.log(`Auth creado: ${u.email}`);
    }
  }
}

async function cargarColeccion(nombre, archivo, camposFecha) {
  const filas = leer(archivo);
  const batch = db.batch();
  for (const fila of filas) {
    const { id, ...datos } = fila;
    for (const campo of camposFecha) {
      if (datos[campo]) datos[campo] = aTimestamp(datos[campo]);
    }
    batch.set(db.collection(nombre).doc(id), datos);
  }
  await batch.commit();
  console.log(`Firestore: ${nombre} -> ${filas.length} documento(s)`);
}

// Fase 1: contenido comunitario (subcolecciones de juntas/{id}/...). La clave del JSON es la ruta.
const CAMPOS_FECHA_COMUNIDAD = ['creado_en', 'actualizado_en', 'cierre_en', 'desde'];

async function cargarComunidad() {
  const datos = leer('comunidad.json');
  for (const [ruta, filas] of Object.entries(datos)) {
    const batch = db.batch();
    for (const fila of filas) {
      const { id, ...campos } = fila;
      for (const campo of CAMPOS_FECHA_COMUNIDAD) {
        if (typeof campos[campo] === 'string') campos[campo] = aTimestamp(campos[campo]);
      }
      batch.set(db.doc(`${ruta}/${id}`), campos);
    }
    await batch.commit();
    console.log(`Firestore: ${ruta} -> ${filas.length} documento(s)`);
  }
}

(async () => {
  await crearUsuariosAuth();
  await cargarColeccion('perfiles', 'perfiles.json', ['creado_en']);
  await cargarColeccion('juntas', 'juntas.json', ['creada_en']);
  await cargarColeccion('membresias', 'membresias.json', ['solicitada_en']);
  await cargarColeccion('membresias_activas', 'membresias_activas.json', []);
  await cargarComunidad();
  console.log('Listo.');
})().catch((e) => {
  console.error('Error:', e);
  process.exit(1);
});
