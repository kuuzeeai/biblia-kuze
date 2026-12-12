package com.kuzeai.biblia

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Oído sin internet con Whisper (sherpa-onnx). Graba hasta que la persona termina de hablar
 * (detector de voz por volumen), amplifica si habló bajito y transcribe en español.
 * Todas las respuestas llegan en el hilo principal.
 */
class Oido(context: Context) {

    interface Escucha {
        /** El micrófono ya está abierto: se puede hablar. */
        fun listo()
        /** La persona terminó de hablar; se está transcribiendo. */
        fun pensando()
        fun texto(frase: String)
        /** No se oyó voz. */
        fun nada()
        fun fallo(mensaje: String)
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    @Volatile var cargando = false
        private set
    @Volatile var error = ""
        private set
    val cargado: Boolean get() = reconocedor != null

    @Volatile private var generacion = 0
    /** Datos de la última escucha (para ver en pantalla por qué falló). */
    @Volatile var info = ""
        private set

    fun cargar(alTerminar: (Boolean) -> Unit) {
        if (cargado || cargando) return
        cargando = true
        Thread {
            var ok = false
            try {
                val config = OfflineRecognizerConfig(
                    modelConfig = OfflineModelConfig(
                        whisper = OfflineWhisperModelConfig(
                            encoder = "whisper/encoder.int8.onnx",
                            decoder = "whisper/decoder.int8.onnx",
                            language = "es",
                            task = "transcribe",
                            tailPaddings = 1000
                        ),
                        tokens = "whisper/tokens.txt",
                        numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
                        provider = "cpu",
                        modelType = "whisper"
                    )
                )
                val r = OfflineRecognizer(assetManager = app.assets, config = config)
                // Calentamiento: la primera transcripción real sale más rápido
                val s = r.createStream()
                s.acceptWaveform(FloatArray(RATE), RATE)
                r.decode(s)
                s.release()
                reconocedor = r
                ok = true
            } catch (e: Throwable) {
                error = e.message ?: e.javaClass.simpleName
            }
            cargando = false
            main.post { alTerminar(ok) }
        }.start()
    }

    fun cancelar() { generacion++ }

    fun escuchar(l: Escucha) {
        val r = reconocedor ?: run { l.fallo("Whisper no está listo: $error"); return }
        val mi = ++generacion
        Thread {
            val vivo = { mi == generacion }
            var grabador: AudioRecord? = null
            try {
                val minimo = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(minimo > 0) { "micrófono no disponible" }
                grabador = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minimo, RATE * 2)
                )
                check(grabador.state == AudioRecord.STATE_INITIALIZED) { "no se pudo abrir el micrófono" }
                grabador.startRecording()
                main.post { if (vivo()) l.listo() }

                val trozo = ShortArray(CHUNK)
                val voz = ArrayList<ShortArray>()
                val previo = ArrayDeque<ShortArray>()
                var hablando = false
                var altos = 0
                var silencios = 0
                var fuertes = 0
                var leidos = 0
                var maxNivel = 0f
                var ruido = 150f
                var calibracion = Float.MAX_VALUE
                var umbral = 250f

                while (vivo()) {
                    val n = grabador.read(trozo, 0, trozo.size)
                    check(n >= 0) { "error del micrófono" }
                    if (n == 0) continue
                    val c = trozo.copyOf(n)
                    val nivel = rms(c)
                    leidos++
                    maxNivel = max(maxNivel, nivel)

                    if (leidos <= CALIBRACION) {
                        // Primer instante: mide el ruido de fondo (sin disparar)
                        calibracion = min(calibracion, nivel)
                        if (leidos == CALIBRACION) {
                            ruido = min(calibracion, 800f)
                            umbral = max(220f, ruido * 2.5f)
                        }
                        previo.addLast(c)
                        while (previo.size > PREVIO) previo.removeFirst()
                        if (leidos < CALIBRACION) continue
                    }

                    if (!hablando) {
                        if (nivel > umbral) altos++ else {
                            altos = 0
                            ruido = ruido * 0.9f + min(nivel, 1500f) * 0.1f
                            umbral = max(220f, ruido * 2.5f)
                        }
                        if (leidos > CALIBRACION) {
                            previo.addLast(c)
                            while (previo.size > PREVIO) previo.removeFirst()
                        }
                        if (altos >= 2) {
                            hablando = true
                            voz.addAll(previo)
                            previo.clear()
                            fuertes = altos
                        } else if (leidos >= MAX_ESPERA) break
                    } else {
                        voz.add(c)
                        if (nivel > umbral) { fuertes++; silencios = 0 }
                        else if (nivel > umbral * 0.6f) silencios = 0
                        else silencios++
                        if (silencios >= FIN_SILENCIO || voz.size >= MAX_VOZ) break
                    }
                }
                if (!vivo()) return@Thread
                try { grabador.stop() } catch (e: Exception) {}

                if (!hablando || fuertes < 3) {
                    info = "No oí voz · nivel máx ${maxNivel.toInt()} · umbral ${umbral.toInt()}"
                    main.post { if (vivo()) l.nada() }
                    return@Thread
                }
                main.post { if (vivo()) l.pensando() }

                val total = voz.sumOf { it.size }
                val audio = FloatArray(total)
                var pos = 0
                var pico = 1
                for (c in voz) for (s in c) { audio[pos++] = s / 32768f; pico = max(pico, abs(s.toInt())) }
                // Si habló bajito, se sube el volumen (sin pasar de 8 veces)
                val ganancia = (0.8f / (pico / 32768f)).coerceIn(1f, 8f)
                if (ganancia > 1f) for (i in audio.indices) audio[i] = (audio[i] * ganancia).coerceIn(-1f, 1f)

                val t0 = System.currentTimeMillis()
                val s = r.createStream()
                s.acceptWaveform(audio, RATE)
                r.decode(s)
                val texto = r.getResult(s).text.trim()
                s.release()
                val seg = (System.currentTimeMillis() - t0) / 1000.0
                info = "voz ${"%.1f".format(total / RATE.toFloat())} s · nivel máx ${maxNivel.toInt()} · umbral ${umbral.toInt()} · whisper ${"%.1f".format(seg)} s"
                main.post {
                    if (vivo()) { if (texto.isBlank()) l.nada() else l.texto(texto) }
                }
            } catch (e: Throwable) {
                val msg = e.message ?: e.javaClass.simpleName
                main.post { if (vivo()) l.fallo(msg) }
            } finally {
                try { grabador?.release() } catch (e: Exception) {}
            }
        }.start()
    }

    private fun rms(c: ShortArray): Float {
        var suma = 0.0
        for (s in c) suma += s.toDouble() * s
        return sqrt(suma / max(c.size, 1)).toFloat()
    }

    companion object {
        private const val RATE = 16000
        private const val CHUNK = 1600          // 100 ms
        private const val CALIBRACION = 3       // 0,3 s para medir el ruido
        private const val PREVIO = 6            // 0,6 s antes de empezar a hablar
        private const val FIN_SILENCIO = 15     // 1,5 s en silencio = terminó
        private const val MAX_ESPERA = 80       // 8 s sin hablar = nada
        private const val MAX_VOZ = 150         // máximo 15 s de voz

        @Volatile private var reconocedor: OfflineRecognizer? = null
    }
}
