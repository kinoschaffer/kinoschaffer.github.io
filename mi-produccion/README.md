# Mi Producción — APK de Android

La app web (`www/`) se empaqueta tal cual dentro de un contenedor Android propio
(`android/`): un WebView que sirve los archivos desde
`https://appassets.androidplatform.net/` y agrega lo que el navegador no da bien
dentro de un APK (cámara con sello en vivo, GPS, linterna, guardar y compartir
fotos, botón atrás). No hace falta Gradle, Capacitor ni Android Studio.

## Sacar el APK (lo más simple: GitHub Actions)

1. En GitHub, pestaña **Actions** → **Mi Producción APK** → **Run workflow**.
   También corre solo cada vez que cambia algo en `mi-produccion/`.
2. Cuando termina, abrí la ejecución y bajá el artefacto **mi-produccion-apk** (un .zip con el .apk).
3. Pasalo al teléfono e instalalo (Android pide permitir "instalar apps desconocidas").

### Firma (importante para poder actualizar)

Sin configurar nada, cada compilación se firma con una llave temporal distinta:
sirve para probar, pero para instalar una versión nueva encima de la anterior hay
que desinstalar primero (y se pierden los datos guardados). Para firmar siempre
con la misma llave, una sola vez:

```bash
keytool -genkeypair -keystore mi-produccion.jks -alias miproduccion \
  -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Mi Produccion"
base64 -w0 mi-produccion.jks   # copiá la salida
```

y en **Settings → Secrets and variables → Actions** creá:

- `MP_KEYSTORE_B64`: la salida de `base64`
- `MP_KS_PASS`: la contraseña que elegiste (la misma para el almacén y la llave)

Guardá el `.jks` en un lugar seguro: si se pierde, no se puede actualizar la app instalada.

## Compilar en una computadora

Requiere el Android SDK con `build-tools;35.0.0` y `platforms;android-35`, Java 17,
ImageMagick (`convert`) y `zip`:

```bash
KEYSTORE=mi-produccion.jks KS_PASS=... ./mi-produccion/android/build.sh
# APK en mi-produccion/android/build/mi-produccion.apk
```

## Nueva versión

Subí `android:versionCode` (y `versionName`) en `android/AndroidManifest.xml`;
Android no instala encima un APK con el mismo o menor `versionCode`.
