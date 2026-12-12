package com.kuzeai.biblia

import java.text.Normalizer

/**
 * Convierte lo que dijo la persona ("Génesis capítulo 4 versículo 10") en un pedido:
 * libro, capítulo y versículo. Tolera errores del reconocedor ("generos capilo cuatro").
 */
object Interprete {

    /** [capitulo] y [versiculo] son índices desde 0. Si [error] no es null, no hay que leer. */
    class Pedido(val libro: Int, val capitulo: Int, val versiculo: Int, val error: String? = null)

    private val PARASITAS = setOf(
        "de", "del", "la", "las", "los", "el", "libro", "san", "s",
        "en", "ese", "esa", "a", "al", "quiero", "leer", "lee", "leeme", "ve", "ir", "vamos", "abre", "abrir",
        "busca", "pon", "ponme", "por", "favor", "me", "dame", "muestra"
    )

    private val ORDINALES = mapOf(
        "primero" to "1", "primera" to "1", "primer" to "1", "uno" to "1", "un" to "1", "una" to "1",
        "segundo" to "2", "segunda" to "2", "dos" to "2",
        "tercero" to "3", "tercera" to "3", "tercer" to "3", "tres" to "3"
    )

    private val UNIDADES = mapOf(
        "uno" to 1, "un" to 1, "una" to 1, "dos" to 2, "tres" to 3, "cuatro" to 4, "cinco" to 5,
        "seis" to 6, "siete" to 7, "ocho" to 8, "nueve" to 9, "diez" to 10, "once" to 11,
        "doce" to 12, "trece" to 13, "catorce" to 14, "quince" to 15, "dieciseis" to 16,
        "diecisiete" to 17, "dieciocho" to 18, "diecinueve" to 19, "veinte" to 20,
        "veintiuno" to 21, "veintiun" to 21, "veintidos" to 22, "veintitres" to 23,
        "veinticuatro" to 24, "veinticinco" to 25, "veintiseis" to 26, "veintisiete" to 27,
        "veintiocho" to 28, "veintinueve" to 29
    )

    private val DECENAS = mapOf(
        "treinta" to 30, "cuarenta" to 40, "cincuenta" to 50, "sesenta" to 60,
        "setenta" to 70, "ochenta" to 80, "noventa" to 90
    )

    fun normalizar(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun palabras(s: String): List<String> =
        normalizar(s).split(" ").filter { it.isNotEmpty() && it !in PARASITAS }

    /** Forma "de sonido" del español: iguala b/v, s/z/c, k/qu/c, j/g, h muda, ll/y y letras dobles. */
    fun fonetica(s: String): String {
        val x = normalizar(s)
            .replace("ch", "#").replace("ll", "y")
            .replace("ge", "je").replace("gi", "ji").replace("gue", "ge").replace("gui", "gi")
            .replace("ce", "se").replace("ci", "si").replace("qu", "k")
            .replace("c", "k").replace("z", "s").replace("v", "b").replace("w", "b")
            .replace("h", "").replace("#", "ch")
        return x.replace(Regex("([a-z])\\1+"), "\$1")
    }

    private val ORDINALES_F by lazy { ORDINALES.mapKeys { fonetica(it.key) } }
    private val NUMEROS_F by lazy {
        (UNIDADES.keys + DECENAS.keys + setOf("ciento", "cien")).associateBy { fonetica(it) }
    }

    /** Cuántos errores de sonido se aceptan según el largo de la palabra. */
    private fun tolerancia(largo: Int, flojo: Boolean = false) = if (flojo) maxOf(1, largo / 2) else when {
        largo <= 3 -> 0
        largo <= 5 -> 1
        else -> largo / 3
    }

    /** Si la palabra suena casi como un número ("cuadro" -> "cuatro"), devuelve ese número. */
    private fun numeroAprox(w: String): String {
        if (w.length < 4 || w in UNIDADES || w in DECENAS || w == "ciento" || w == "cien") return w
        if (esCapitulo(w) || esVersiculo(w)) return w
        val f = fonetica(w)
        var mejor = w
        var md = Int.MAX_VALUE
        for ((kf, orig) in NUMEROS_F) {
            val d = distancia(f, kf)
            if (d <= (if (kf.length <= 6) 1 else 2) && d < md) { md = d; mejor = orig }
        }
        return mejor
    }

    fun distancia(a: String, b: String): Int {
        var anterior = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val actual = IntArray(b.length + 1)
            actual[0] = i
            for (j in 1..b.length) {
                val costo = if (a[i - 1] == b[j - 1]) 0 else 1
                actual[j] = minOf(actual[j - 1] + 1, anterior[j] + 1, anterior[j - 1] + costo)
            }
            anterior = actual
        }
        return anterior[b.length]
    }

    /** Lee un número (en cifras o en palabras) desde la posición [i]. Devuelve (valor, palabras usadas). */
    private fun numero(t: List<String>, i: Int): Pair<Int, Int>? {
        t.getOrNull(i)?.toIntOrNull()?.let { return it to 1 }
        var total = 0
        var j = i
        var hay = false
        if (t.getOrNull(j) == "ciento" || t.getOrNull(j) == "cien") {
            total = 100; j++; hay = true
        }
        val decena = DECENAS[t.getOrNull(j) ?: ""]
        if (decena != null) {
            total += decena; j++; hay = true
            if (t.getOrNull(j) == "y") {
                val u = UNIDADES[t.getOrNull(j + 1) ?: ""]
                if (u != null && u in 1..9) { total += u; j += 2 }
            }
        } else {
            val u = UNIDADES[t.getOrNull(j) ?: ""]
            if (u != null) { total += u; j++; hay = true }
        }
        return if (hay) total to (j - i) else null
    }

    private fun esCapitulo(w: String) =
        w.length >= 3 && (w.startsWith("cap") || distancia(w, "capitulo") <= 3)

    private fun esVersiculo(w: String) =
        w.length >= 4 && (w.startsWith("vers") || distancia(w, "versiculo") <= 3)

    /** [flojo]: segunda pasada que acepta más errores (cuando la exacta no encontró nada). */
    fun interpretar(libros: List<Libro>, frase: String, flojo: Boolean = false): Pedido? {
        val t = palabras(frase)
        if (t.isEmpty()) return null
        val tf = t.map { fonetica(it) }
        val nombres = libros.map { fonetica(palabras(it.nombre).joinToString(" ")) }

        var mejorLibro = -1
        var mejorDist = Int.MAX_VALUE
        var mejorLargo = 0
        var mejorFin = 0
        for (s in t.indices) {
            for (k in 1..3) {
                if (s + k > t.size) break
                if (t.subList(s, s + k).any { esCapitulo(it) || esVersiculo(it) }) continue
                val cand = tf.subList(s, s + k).toMutableList()
                if (k > 1) ORDINALES_F[cand[0]]?.let { cand[0] = it }
                val c = cand.joinToString(" ")
                for ((i, n) in nombres.withIndex()) {
                    if (c.isEmpty() || n.isEmpty()) continue
                    if (flojo && c.length < 4) continue
                    if (c[0].isDigit() != n[0].isDigit()) continue
                    if (c[0].isDigit() && c[0] != n[0]) continue
                    var d = distancia(c, n)
                    // Palabra cortada ("gene", "salm"): vale como casi igual si es el comienzo del nombre
                    if (c.length >= 4 && n.startsWith(c)) d = minOf(d, 1)
                    if (d > tolerancia(n.length, flojo)) continue
                    if (d < mejorDist || (d == mejorDist && k > mejorLargo)) {
                        mejorDist = d; mejorLibro = i; mejorLargo = k; mejorFin = s + k
                    }
                }
            }
        }
        if (mejorLibro < 0) return null

        val resto = t.drop(mejorFin).map { numeroAprox(it) }
        var cap: Int? = null
        var ver: Int? = null
        var capExplicito = false
        var i = 0
        while (i < resto.size) {
            val w = resto[i]
            if (esCapitulo(w)) {
                val n = numero(resto, i + 1)
                if (n != null) { cap = n.first; capExplicito = true; i += 1 + n.second } else i++
            } else if (esVersiculo(w)) {
                val n = numero(resto, i + 1)
                if (n != null) { ver = n.first; i += 1 + n.second } else i++
            } else {
                val n = numero(resto, i)
                if (n != null) {
                    if (cap == null) cap = n.first else if (ver == null) ver = n.first
                    i += n.second
                } else i++
            }
        }

        // Pasada tolerante: solo vale si además se oyó un capítulo o versículo
        if (flojo && cap == null && ver == null) return null

        val libro = libros[mejorLibro]
        var capitulo = cap ?: 1
        // Libros de un solo capítulo (Judas, 2 Juan…): "Judas 5" se entiende como versículo 5
        if (libro.capitulos.size == 1 && cap != null && ver == null && !capExplicito) {
            ver = cap
            capitulo = 1
        }
        if (capitulo < 1 || capitulo > libro.capitulos.size) {
            return Pedido(mejorLibro, 0, 0,
                "${libro.nombre} tiene ${libro.capitulos.size} capítulos. Ese capítulo no existe.")
        }
        val versos = libro.capitulos[capitulo - 1]
        var indiceVerso = 0
        if (ver != null) {
            indiceVerso = versos.indexOfFirst { it.first == ver }
            if (indiceVerso < 0) {
                return Pedido(mejorLibro, capitulo - 1, 0, "Ese versículo no existe en ese capítulo.")
            }
        }
        return Pedido(mejorLibro, capitulo - 1, indiceVerso)
    }
}
