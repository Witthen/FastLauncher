# Guía de mantenimiento
- Trabajar en una rama y compilar antes de instalar; no cambiar el HOME físico sin permiso.
- Primero usar el instalador con -SoloInstalar. Mantener el launcher original y verificadores de seguridad activos.
- Restaurar con deshacer.ps1 y su registro exacto. No adivinar estados anteriores ni usar debloat por defecto.
- El mando móvil solo controla FastLauncher, mediante PIN local, sin acceso global ni ADB.
- No guardar seriales, claves ADB ni estados de usuarios en GitHub. Revisar git diff y tests.
- El APK debug no sustituye automáticamente a un APK firmado con otra clave. Mantener la versión estable hasta validar la beta.
