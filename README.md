# FastLauncher 2.0 beta · Glass
Launcher ligero de Android TV / Google TV (Android 8+). Interfaz de TV, mando D-pad y configuración local. No requiere cuenta ni servicios en la nube para el mando.

## Novedades
- Inicio Glass con paisaje vectorial original, dock translúcido, reloj, foco visible y favoritos personalizables.
- Apps abre la biblioteca alfabética; Buscar filtra por nombre o paquete. Abajo desde el dock abre la biblioteca; Atrás vuelve a Inicio. Mantén Apps o abre Herramientas → Biblioteca por categorías para elegir juegos, audio, vídeo, otras y recientes (solo apps abiertas desde el launcher).
- Mantén OK sobre una app para fijarla, ordenarla, quitarla del dock u ocultarla. Ajustes permite recuperar las ocultas.
- Ajustes: 3–6 columnas, modo ligero, fondo personalizado desde un selector de archivos (si disponible), y tiempo opcional por ciudad mediante Open-Meteo. El clima está apagado por defecto.
- Lectura asíncrona de apps, actualización tras cambios de paquetes, sin cerrar procesos de otras aplicaciones.
- Entradas HDMI, ajustes de Wi-Fi, Bluetooth, sonido y salvapantallas existentes; sujetos a compatibilidad del fabricante. Multimedia es opcional: solo se muestran sesiones compatibles si otorgas acceso manualmente.
- Instalador conservador, con registro y restauración del HOME anterior; no desactiva verificadores de seguridad.

## Usar el móvil como mando
1. TV y móvil en la misma red Wi-Fi/Ethernet privada, de confianza.
2. En FastLauncher, abre Herramientas → Mando móvil. Aparecen un QR, una dirección local y PIN de seis cifras.
3. Escanea el QR con la cámara o abre la dirección en Safari/Chrome; escribe el PIN. Pulsa Listo con el mando físico para cerrar el cuadro de la TV.
4. Usa flechas, OK, Atrás y el campo de búsqueda del móvil. El mando controla únicamente FastLauncher (no escribe dentro de Netflix, YouTube ni otras apps).
5. El servidor se cierra al salir del launcher, detenerlo o expirar la sesión. PIN válido 5 minutos; sesión inactiva 15 minutos. HTTP local sin cifrar: no exponer a internet, no usar en redes públicas.

## Instalar y probar (Windows)
Descarga el APK de la compilación correcta en **Actions** de GitHub, comprueba el origen y descomprime el artefacto. Activa depuración ADB en tu propia TV y conecta por IP, autorizando el aviso en pantalla.

Prueba primero sin cambiar HOME:
```powershell
.\instalar.ps1 -TvHost 192.168.1.50 -Apk .\app-debug.apk -SoloInstalar
```
Abre FastLauncher desde el launcher original. Si funciona y quieres convertirlo en HOME:
```powershell
.\instalar.ps1 -TvHost 192.168.1.50 -Apk .\app-debug.apk
```
No desinstala el launcher de fábrica. El debloat es opcional con `-Debloat` y requiere un perfil válido; se recomienda dejarlo desactivado. La TV conserva sus verificadores. No se conceden permisos especiales de forma automática. Para actualizar una instalación previa, Android exige la misma firma que el APK instalado.

Restaurar HOME y los estados de paquetes registrados:
```powershell
.\deshacer.ps1 -TvHost 192.168.1.50
```
Conserva el registro local de la instalación. La restauración no revierte la versión binaria del APK ni elimina preferencias; no se adivina un HOME previo que no esté registrado.

## Compilación
Java 17 y Android SDK 34. En Windows, desde `launcher`: `gradlew.bat assembleDebug`. Linux: `./gradlew assembleDebug`.
El workflow de Actions genera un APK debug de prueba; no es una release estable ni APK universalmente compatible. La instalación física y compatibilidad HDMI/firmas se validarán en el televisor.

## Pruebas
`powershell -ExecutionPolicy Bypass -File tests/test-mobile-remote.ps1`: pruebas de protocolo HTTP local con sockets reales y stubs de Android. No simulan el hardware de TV.
`python -B tools/test_safe_install.py`: pruebas simuladas del instalador y restauración.
Consulta el workflow Android para el resultado de compilación y lint.

### Mando completo desde el móvil
El mando web local controla la pantalla de FastLauncher; la sesión se conserva al abrir otra aplicación, pero los comandos se rechazan hasta volver a FastLauncher. Para controlar todo Android TV (incluidos teclado y aplicaciones), usa el mando nativo de Google TV o Google Home en Android o iOS, en la misma red Wi-Fi. No necesita ADB ni permisos de accesibilidad. [Guía oficial](https://support.google.com/googletv/answer/11136134?co=GENIE.Platform%3DiOS&hl=es). Referencia técnica: [androidtvremote2](https://github.com/tronikos/androidtvremote2).
El mando web mantiene la pantalla despierta durante una sesión activa del launcher, revocable desde Atajos; el código expira a los 5 minutos y la sesión tras 8 horas de inactividad.
