package com.audioscribe.glass

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Divide in paragrafi un testo gia punteggiato.
 *
 * Port in Kotlin di tinypar, dal progetto TinyASR di Telegram (Apache 2.0,
 * https://github.com/dkaraush/tinyasr, src/tinypar.rs). E un transformer di
 * ~790 KB: per ogni frase stima la probabilita che li inizi un nuovo
 * paragrafo. Non cambia mai le parole, decide solo dove andare a capo.
 */
class TinyPar(data: ByteArray) {

  private class Layer(
    val qkvW: FloatArray, val qkvB: FloatArray, val outW: FloatArray, val outB: FloatArray,
    val ff1W: FloatArray, val ff1B: FloatArray, val ff2W: FloatArray, val ff2B: FloatArray,
    val n1W: FloatArray, val n1B: FloatArray, val n2W: FloatArray, val n2B: FloatArray,
  )

  private val langs: List<String>
  private val tauPp: Float
  private val tauNl: Float
  private val emb: FloatArray
  private val langEmb: FloatArray
  private val inW: FloatArray
  private val inB: FloatArray
  private val inNW: FloatArray
  private val inNB: FloatArray
  private val posEmb: FloatArray
  private val layers: List<Layer>
  private val hNW: FloatArray
  private val hNB: FloatArray
  private val h1W: FloatArray
  private val h1B: FloatArray
  private val h3W: FloatArray
  private val h3B: FloatArray

  init {
    require(data.size > 12 && String(data, 0, 5, Charsets.US_ASCII) == "TPAR4") { "Modello paragrafi non valido." }
    val headerLen = u16(data, 8) or (u16(data, 10) shl 16)
    val header = String(data, 12, headerLen, Charsets.UTF_8)
    langs = Regex("\"([^\"]*)\"")
      .findAll(Regex("\"lang_list\":\\s*\\[([^\\]]*)\\]").find(header)!!.groupValues[1])
      .map { it.groupValues[1] }.toList()
    tauPp = max(number(header, "tau_pp"), BALANCED_TAU_PP)
    tauNl = number(header, "tau_nl")

    var off = 12 + headerLen
    val tensors = HashMap<String, FloatArray>()
    val list = header.substring(header.indexOf("\"tensors\":"))
    for (m in Regex("\\{[^}]*\\}").findAll(list)) {
      val obj = m.value
      val name = Regex("\"name\":\\s*\"([^\"]*)\"").find(obj)!!.groupValues[1]
      val size = Regex("\"shape\":\\s*\\[([^\\]]*)\\]").find(obj)!!.groupValues[1]
        .split(',').fold(1) { acc, d -> acc * d.trim().toInt() }
      if (obj.contains("q4g64")) {
        // 4 bit per peso, una scala f16 ogni 64 pesi.
        val packed = number(obj, "n_packed").toInt()
        val scales = off + packed
        val start = off
        tensors[name] = FloatArray(size) { i ->
          val b = data[start + i / 2].toInt() and 0xff
          val q = (if (i % 2 == 0) b and 0x0f else b shr 4) - 8
          q * f16(u16(data, scales + 2 * (i / 64)))
        }
        off = scales + number(obj, "n_scales").toInt()
      } else {
        val start = off
        tensors[name] = FloatArray(size) { i -> f16(u16(data, start + 2 * i)) }
        off += number(obj, "n_bytes").toInt()
      }
    }

    fun t(name: String) = tensors[name] ?: error("Tensore mancante: $name")
    emb = t("emb.weight")
    langEmb = t("lang_emb.weight")
    inW = t("in_proj.0.weight"); inB = t("in_proj.0.bias")
    inNW = t("in_proj.1.weight"); inNB = t("in_proj.1.bias")
    posEmb = t("pos_emb.weight")
    layers = List(N_LAYERS) { l ->
      val p = "encoder.layers.$l"
      Layer(
        t("$p.self_attn.in_proj_weight"), t("$p.self_attn.in_proj_bias"),
        t("$p.self_attn.out_proj.weight"), t("$p.self_attn.out_proj.bias"),
        t("$p.linear1.weight"), t("$p.linear1.bias"), t("$p.linear2.weight"), t("$p.linear2.bias"),
        t("$p.norm1.weight"), t("$p.norm1.bias"), t("$p.norm2.weight"), t("$p.norm2.bias"),
      )
    }
    hNW = t("head.0.weight"); hNB = t("head.0.bias")
    h1W = t("head.1.weight"); h1B = t("head.1.bias")
    h3W = t("head.3.weight"); h3B = t("head.3.bias")
  }

  /** Restituisce `text` con gli a capo; sotto i 300 caratteri lo lascia intero. */
  fun format(text: String, lang: String): String {
    val sents = splitSentences(text)
    val lengths = sents.map { it.codePointCount(0, it.length) }
    if (sents.size < 2 || lengths.sum() < MIN_PARA_CHARS) return sents.joinToString(" ")
    val breaks = chooseBreaks(probabilities(sents, lang), lengths)
    return buildString {
      sents.forEachIndexed { i, s ->
        if (i > 0) append(when (breaks[i]) { 2 -> "\n\n"; 1 -> "\n"; else -> " " })
        append(s)
      }
    }
  }

  /** Finestre di 60 frasi con 4 di sovrapposizione (il modello ne vede al massimo 64). */
  private fun probabilities(sents: List<String>, lang: String): Array<FloatArray> {
    val n = sents.size
    val all = Array(n) { floatArrayOf(1f, 0f, 0f) }
    var start = 0
    while (start < n) {
      val end = min(start + 60, n)
      val p = predict(sents.subList(start, end), lang)
      for (k in (if (start == 0) 1 else min(4, p.size)) until p.size) all[start + k] = p[k]
      if (end >= n) break
      start += 56
    }
    return all
  }

  private fun chooseBreaks(probs: Array<FloatArray>, lengths: List<Int>): IntArray {
    val n = probs.size
    val breaks = IntArray(n)
    for (i in 1 until n) {
      val (_, p1, p2) = probs[i]
      breaks[i] = if (p1 >= tauNl && p1 >= p2) 1 else if (p2 >= tauPp) 2 else 0
    }
    // Niente paragrafi minuscoli: almeno 2 frasi e 180 caratteri.
    var last = 0
    for (i in 1 until n) {
      if (breaks[i] == 2) {
        val chars = (last until i).sumOf { lengths[it] }
        if (i - last < MIN_BLOCK_SENTS || chars < MIN_BLOCK_CHARS) breaks[i] = 0 else last = i
      } else if (breaks[i] == 1) {
        last = i
      }
    }
    // Niente muri di testo: oltre 8 frasi spezza nel punto piu probabile.
    last = 0
    var i = 1
    while (i < n) {
      if (breaks[i] != 0) {
        last = i
      } else if (i - last >= 8) {
        var best = last + 3
        for (j in best..i) if (probs[j][2] > probs[best][2]) best = j
        if (probs[best][2] >= 0.22f) {
          breaks[best] = 2
          last = best
          i = best
        }
      }
      i++
    }
    return breaks
  }

  /** Per ogni frase: probabilita di [nessuna interruzione, a capo, nuovo paragrafo] prima di essa. */
  internal fun predict(sents: List<String>, lang: String): Array<FloatArray> {
    val n = sents.size
    val feats = features(sents, max(0, langs.indexOf(lang.substringBefore('-').lowercase())))

    val lin = linear(feats, n, IN_DIM, inW, inB, D)
    val h = FloatArray(n * D)
    for (i in 0 until n) {
      layerNorm(lin, i * D, D, inNW, inNB, h, i * D)
      for (d in 0 until D) h[i * D + d] = gelu(h[i * D + d]) + posEmb[min(i, MAX_POS - 1) * D + d]
    }

    val norm = FloatArray(n * D)
    for (l in layers) {
      for (i in 0 until n) layerNorm(h, i * D, D, l.n1W, l.n1B, norm, i * D)
      val att = attention(linear(norm, n, D, l.qkvW, l.qkvB, 3 * D), n)
      val proj = linear(att, n, D, l.outW, l.outB, D)
      for (k in h.indices) h[k] += proj[k]

      for (i in 0 until n) layerNorm(h, i * D, D, l.n2W, l.n2B, norm, i * D)
      val mid = linear(norm, n, D, l.ff1W, l.ff1B, FFN)
      for (k in mid.indices) mid[k] = gelu(mid[k])
      val ff = linear(mid, n, FFN, l.ff2W, l.ff2B, D)
      for (k in h.indices) h[k] += ff[k]
    }

    // Testa: confronta ogni frase con la precedente.
    val pair = FloatArray(2 * D)
    val pairs = FloatArray(n * 2 * D)
    for (i in 0 until n) {
      h.copyInto(pair, 0, max(0, i - 1) * D, max(0, i - 1) * D + D)
      h.copyInto(pair, D, i * D, i * D + D)
      layerNorm(pair, 0, 2 * D, hNW, hNB, pairs, i * 2 * D)
    }
    val h1 = linear(pairs, n, 2 * D, h1W, h1B, D)
    for (k in h1.indices) h1[k] = gelu(h1[k])
    val logits = linear(h1, n, D, h3W, h3B, 3)
    return Array(n) { i ->
      val l = logits.copyOfRange(i * 3, i * 3 + 3)
      val top = l.max()
      val e = FloatArray(3) { exp(l[it] - top) }
      val sum = e.sum()
      FloatArray(3) { e[it] / sum }
    }
  }

  private fun attention(qkv: FloatArray, n: Int): FloatArray {
    val out = FloatArray(n * D)
    val scores = FloatArray(n)
    val scale = 1f / sqrt(HEAD_DIM.toFloat())
    for (head in 0 until D / HEAD_DIM) {
      val ho = head * HEAD_DIM
      for (i in 0 until n) {
        var top = Float.NEGATIVE_INFINITY
        for (j in 0 until n) {
          var dot = 0f
          for (d in 0 until HEAD_DIM) dot += qkv[i * 3 * D + ho + d] * qkv[j * 3 * D + D + ho + d]
          scores[j] = dot * scale
          top = max(top, scores[j])
        }
        var sum = 0f
        for (j in 0 until n) { scores[j] = exp(scores[j] - top); sum += scores[j] }
        for (j in 0 until n) {
          val w = scores[j] / sum
          for (d in 0 until HEAD_DIM) out[i * D + ho + d] += w * qkv[j * 3 * D + 2 * D + ho + d]
        }
      }
    }
    return out
  }

  private fun features(sents: List<String>, langId: Int): FloatArray {
    val n = sents.size
    val grams = sents.map { lexicalSet(it) }
    val words = sents.map { wordSet(it) }
    val feats = FloatArray(n * IN_DIM)
    for (i in 0 until n) {
      val s = sents[i]
      val cps = s.codePoints().toArray()
      val base = i * IN_DIM
      embedBag(text(cps, 0, 24), feats, base)
      embedBag(text(cps, 0, 220), feats, base + EMB)
      embedBag(text(cps, max(0, cps.size - 20), cps.size), feats, base + 2 * EMB)

      fun near(from: Int): Float =
        if (i == 0) 0f else jaccard((max(0, from) until i).flatMapTo(HashSet()) { grams[it] }, grams[i])
      val lastCh = cps.lastOrNull()?.toChar() ?: ' '
      val firstCh = cps.firstOrNull()?.toChar() ?: ' '
      val sc = floatArrayOf(
        ln(1f + cps.size) / 5f,
        ln(1f + s.split(WHITESPACE).count { it.isNotEmpty() }) / 4f,
        flag(lastCh == '?'),
        flag(lastCh == '!'),
        flag(lastCh == ':'),
        flag(s.endsWith("...") || s.endsWith("…")),
        flag(s.any { it in '0'..'9' }),
        flag(firstCh in "\"'«“—-"),
        near(i - 1), near(i - 2), near(i - 3),
        if (i + 1 < n) jaccard(grams[i], grams[i + 1]) else 0f,
        if (i > 0) jaccard(words[i - 1], words[i]) else 0f,
        0f, 0f, // durata delle pause: non disponibile, il modello lo prevede
      )
      sc.copyInto(feats, base + 3 * EMB)
      langEmb.copyInto(feats, base + 3 * EMB + sc.size, langId * LANG_EMB, (langId + 1) * LANG_EMB)
    }
    return feats
  }

  /** Media degli embedding dei trigrammi di caratteri, con hashing FNV-1a. */
  private fun embedBag(s: String, out: FloatArray, at: Int) {
    val cps = (" " + s.trim().lowercase() + " ").codePoints().toArray()
    val count = max(1, cps.size - 2)
    for (i in 0 until count) {
      var hash = -2128831035 // 2166136261
      for (b in text(cps, i, min(i + 3, cps.size)).toByteArray(Charsets.UTF_8)) {
        hash = (hash xor (b.toInt() and 0xff)) * 16777619
      }
      val row = Integer.remainderUnsigned(hash, BUCKETS) * EMB
      for (d in 0 until EMB) out[at + d] += emb[row + d]
    }
    for (d in 0 until EMB) out[at + d] /= count.toFloat()
  }

  companion object {
    private const val BUCKETS = 8192
    private const val EMB = 64
    private const val LANG_EMB = 16
    private const val IN_DIM = EMB * 3 + 15 + LANG_EMB
    private const val D = 160
    private const val HEAD_DIM = 40
    private const val FFN = 320
    private const val N_LAYERS = 4
    private const val MAX_POS = 64
    private const val MIN_PARA_CHARS = 300
    private const val MIN_BLOCK_SENTS = 2
    private const val MIN_BLOCK_CHARS = 180
    private const val BALANCED_TAU_PP = 0.50f
    private val WHITESPACE = Regex("\\s+")

    private fun flag(b: Boolean) = if (b) 1f else 0f

    private fun u16(d: ByteArray, i: Int) = (d[i].toInt() and 0xff) or ((d[i + 1].toInt() and 0xff) shl 8)

    private fun f16(bits: Int): Float {
      val sign = if (bits and 0x8000 != 0) -1f else 1f
      val e = (bits shr 10) and 0x1f
      val m = bits and 0x3ff
      return if (e == 0) sign * m * 5.9604645e-8f // 2^-24
      else sign * Float.fromBits(((e + 112) shl 23) or (m shl 13))
    }

    private fun number(json: String, key: String) =
      Regex("\"$key\":\\s*([-+0-9.eE]+)").find(json)!!.groupValues[1].toFloat()

    private fun text(cps: IntArray, from: Int, to: Int) = String(cps, from, min(to, cps.size) - from)

    private fun gelu(x: Float) = 0.5f * x * (1f + tanh(0.7978845608f * (x + 0.044715f * x * x * x)))

    private fun layerNorm(x: FloatArray, at: Int, d: Int, w: FloatArray, b: FloatArray, out: FloatArray, to: Int) {
      var mean = 0f
      for (i in 0 until d) mean += x[at + i]
      mean /= d
      var variance = 0f
      for (i in 0 until d) { val t = x[at + i] - mean; variance += t * t }
      val inv = 1f / sqrt(variance / d + 1e-5f)
      for (i in 0 until d) out[to + i] = (x[at + i] - mean) * inv * w[i] + b[i]
    }

    private fun linear(x: FloatArray, n: Int, inDim: Int, w: FloatArray, b: FloatArray, outDim: Int): FloatArray {
      val out = FloatArray(n * outDim)
      for (i in 0 until n) for (o in 0 until outDim) {
        var acc = b[o]
        for (k in 0 until inDim) acc += w[o * inDim + k] * x[i * inDim + k]
        out[i * outDim + o] = acc
      }
      return out
    }

    private fun lexicalSet(s: String): Set<String> {
      val cps = s.trim().lowercase().codePoints().toArray().let { it.copyOf(min(220, it.size)) }
      if (cps.size < 4) return if (cps.isEmpty()) emptySet() else setOf(text(cps, 0, cps.size))
      return (0..cps.size - 4).mapTo(HashSet()) { text(cps, it, it + 4) }
    }

    private fun wordSet(s: String): Set<String> =
      Regex("[\\p{L}\\p{N}_]+").findAll(s.lowercase()).map { it.value }.filter { it.length >= 3 }.toSet()

    private fun jaccard(a: Set<String>, b: Set<String>): Float {
      if (a.isEmpty() || b.isEmpty()) return 0f
      val inter = a.count { it in b }
      return inter.toFloat() / (a.size + b.size - inter)
    }

    /** Frasi chiuse da . ! ?, senza spezzare dopo i puntini o prima di una minuscola (abbreviazioni). */
    internal fun splitSentences(text: String): List<String> {
      val words = text.split(WHITESPACE).filter { it.isNotEmpty() }
      val out = ArrayList<String>()
      var from = 0
      for (i in words.indices) {
        val nextLower = words.getOrNull(i + 1)?.firstOrNull { it.isLetter() }?.isLowerCase() == true
        val w = words[i].trimEnd('"', '\'', '»', '”', ')', ']')
        val ends = !w.endsWith("...") && !w.endsWith("…") && w.lastOrNull()?.let { it in ".!?" } == true
        if (i == words.lastIndex || (ends && !nextLower)) {
          out.add(words.subList(from, i + 1).joinToString(" "))
          from = i + 1
        }
      }
      return out
    }
  }
}
