# NOTAS
## Hecho
- App Android (Kotlin). Sabor "voz": bola que escucha y lee la Biblia. Oír sin internet con Vosk (modelo es en assets, se baja en el workflow). Hablar con TTS del teléfono.
- Ahora: errores de Vosk visibles en pantalla, reintento al tocar, aviso en texto si la voz no suena, y se ofrece instalar la voz en español del teléfono (ACTION_INSTALL_TTS_DATA) si no hay una sin internet.
- Interprete.kt: comparación por sonido (b/v, s/z/c, j/g, h muda…), palabras cortadas (prefijo) y números mal dichos ("cuadro"->cuatro).
## Falta
- Probar en el teléfono SIN internet (modo avión) con el APK "voz" y ver qué texto sale en pantalla.
- Si no hay voz sin internet: valorar voz propia dentro de la app (piper/sherpa-onnx).
## Cómo probar
- Push a main -> Actions "Build Debug APK" -> artefacto APK voz. Instalar, abrir con internet una vez, luego modo avión.
- Si aún falla: confirmar en voz alta cuando dude; o pasar a Whisper (sherpa-onnx).
