package com.kuzeai.biblia

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Oído sin internet con Fast-Conformer en español (sherpa-onnx).
 * El micrófono queda abierto mientras la pantalla está visible (abrirMic/cerrarMic), así al tocar
 * la bola ya está listo y no se pierde el inicio de la frase. Detecta cuándo termina de hablar
 * por volumen y transcribe. Todas las respuestas llegan en el hilo principal.
 */
class Oido(context: Context) {

    interface Escucha {
        /** Ya se puede hablar. */
        fun listo()
        /** La persona terminó de hablar; se está transcribiendo. */
        fun pensando()
        fun texto(frase: String)
        /** No se oyó voz. */
        fun nada()
        fun fallo(mensaje: String)
    }

    private inner class Sesion(val l: Escucha, val id: Int) {
        val voz = ArrayList<ShortArray>()
        val umbral = min(1200f, max(220f, ruido * 2.5f))
        var avisado = false
        var hablando = false
        var altos = 0
        var silencios = 0
        var fuertes = 0
        var leidos = 0
        var maxNivel = 0f
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    @Volatile var cargando = false
        private set
    @Volatile var error = ""
        private set
    val cargado: Boolean get() = reconocedor != null
    /** Datos de la última escucha (para ver en pantalla por qué falló). */
    @Volatile var info = ""
        private set

    @Volatile private var generacion = 0
    @Volatile private var sesion: Sesion? = null
    @Volatile private var abierto = false
    @Volatile private var capturaId = 0
    @Volatile private var ruido = 150f
    private val previo = ArrayDeque<ShortArray>() // solo lo toca el hilo de captura

    // ---------- Modelo ----------

    fun cargar(alTerminar: (Boolean) -> Unit) {
        if (cargado || cargando) return
        cargando = true
        Thread {
            var ok = false
            try {
                val config = OfflineRecognizerConfig(
                    modelConfig = OfflineModelConfig(
                        nemo = OfflineNemoEncDecCtcModelConfig(model = "modelo/model.int8.onnx"),
                        tokens = "modelo/tokens.txt",
                        numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
                        provider = "cpu"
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

    // ---------- Micrófono siempre abierto ----------

    fun abrirMic() {
        if (abierto) return
        abierto = true
        val id = ++capturaId
        Thread { captura(id) }.start()
    }

    fun cerrarMic() {
        abierto = false
        capturaId++
        generacion++
        sesion = null
    }

    private fun captura(id: Int) {
        var rec: AudioRecord? = null
        try {
            val minimo = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimo > 0) { "micrófono no disponible" }
            rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minimo, RATE * 2)
            )
            check(rec.state == AudioRecord.STATE_INITIALIZED) { "no se pudo abrir el micrófono" }
            rec.startRecording()
            val trozo = ShortArray(CHUNK)
            while (abierto && id == capturaId) {
                val n = rec.read(trozo, 0, trozo.size)
                check(n >= 0) { "error del micrófono" }
                if (n == 0) continue
                val c = trozo.copyOf(n)
                val nivel = rms(c)
                val s = sesion
                if (s == null) {
                    // En reposo: aprende el ruido de fondo y guarda el último instante
                    ruido = (ruido * 0.97f + min(nivel, 500f) * 0.03f).coerceAtMost(500f)
                    guardarPrevio(c)
                } else {
                    sesionConChunk(s, c, nivel)
                }
            }
        } catch (e: Throwable) {
            val msg = e.message ?: e.javaClass.simpleName
            val s = sesion
            sesion = null
            if (s != null) main.post { if (s.id == generacion) s.l.fallo(msg) }
        } finally {
            try { rec?.stop() } catch (e: Exception) {}
            try { rec?.release() } catch (e: Exception) {}
            if (id == capturaId) abierto = false
        }
    }

    private fun guardarPrevio(c: ShortArray) {
        previo.addLast(c)
        while (previo.size > PREVIO) previo.removeFirst()
    }

    // ---------- Escuchar una frase ----------

    fun escuchar(l: Escucha) {
        if (reconocedor == null) { l.fallo("El modelo de voz no está listo: $error"); return }
        val s = Sesion(l, ++generacion)
        sesion = s
        if (!abierto) abrirMic()
    }

    fun cancelar() {
        generacion++
        sesion = null
    }

    private fun sesionConChunk(s: Sesion, c: ShortArray, nivel: Float) {
        if (s.id != generacion) { sesion = null; return }
        if (!s.avisado) {
            s.avisado = true
            main.post { if (s.id == generacion) s.l.listo() }
        }
        s.leidos++
        s.maxNivel = max(s.maxNivel, nivel)

        if (!s.hablando) {
            if (nivel > s.umbral) s.altos++ else s.altos = 0
            guardarPrevio(c)
            if (s.altos >= 2) {
                s.hablando = true
                s.voz.addAll(previo)
                previo.clear()
                s.fuertes = s.altos
            } else if (s.leidos >= MAX_ESPERA) {
                terminar(s)
            }
        } else {
            s.voz.add(c)
            if (nivel > s.umbral) { s.fuertes++; s.silencios = 0 }
            else if (nivel > s.umbral * 0.6f) s.silencios = 0
            else s.silencios++
            if (s.silencios >= FIN_SILENCIO || s.voz.size >= MAX_VOZ) terminar(s)
        }
    }

    private fun terminar(s: Sesion) {
        sesion = null
        if (!s.hablando || s.fuertes < 3) {
            info = "No oí voz · nivel máx ${s.maxNivel.toInt()} · umbral ${s.umbral.toInt()}"
            main.post { if (s.id == generacion) s.l.nada() }
            return
        }
        main.post { if (s.id == generacion) s.l.pensando() }
        val r = reconocedor ?: return
        Thread {
            try {
                val total = s.voz.sumOf { it.size }
                val audio = FloatArray(total)
                var pos = 0
                var pico = 1
                for (c in s.voz) for (m in c) { audio[pos++] = m / 32768f; pico = max(pico, abs(m.toInt())) }
                // Si habló bajito, se sube el volumen (sin pasar de 8 veces)
                val ganancia = (0.8f / (pico / 32768f)).coerceIn(1f, 8f)
                if (ganancia > 1f) for (i in audio.indices) audio[i] = (audio[i] * ganancia).coerceIn(-1f, 1f)

                val t0 = System.currentTimeMillis()
                val st = r.createStream()
                st.acceptWaveform(audio, RATE)
                r.decode(st)
                val texto = r.getResult(st).text.trim()
                st.release()
                val seg = (System.currentTimeMillis() - t0) / 1000.0
                info = "voz ${"%.1f".format(total / RATE.toFloat())} s · nivel máx ${s.maxNivel.toInt()} · umbral ${s.umbral.toInt()} · modelo ${"%.1f".format(seg)} s"
                main.post {
                    if (s.id == generacion) { if (texto.isBlank()) s.l.nada() else s.l.texto(texto) }
                }
            } catch (e: Throwable) {
                val msg = e.message ?: e.javaClass.simpleName
                main.post { if (s.id == generacion) s.l.fallo(msg) }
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
        private const val PREVIO = 6            // 0,6 s antes de empezar a hablar
        private const val FIN_SILENCIO = 12     // 1,2 s en silencio = terminó
        private const val MAX_ESPERA = 80       // 8 s sin hablar = nada
        private const val MAX_VOZ = 150         // máximo 15 s de voz

        @Volatile private var reconocedor: OfflineRecognizer? = null
    }
}
