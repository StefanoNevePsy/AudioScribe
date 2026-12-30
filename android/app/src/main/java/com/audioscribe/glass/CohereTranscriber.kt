package com.audioscribe.glass

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Cohere Transcribe 2.0, nelle versioni Nano e 2B.
 *
 * A differenza di Parakeet il decoder scrive il testo un token alla volta,
 * come un modello linguistico: riceve un prompt di 6 token e va avanti fino a
 * <|endoftext|>. Oltre i 35 s il modello salta delle frasi: i blocchi vanno
 * tenuti piu corti (ci pensa chi chiama).
 *
 * Le due versioni condividono prompt e vocabolario, ma sono esportate in modo
 * diverso:
 *  - Nano (istupakov, formato onnx-asr): una sola cache che cresce;
 *  - 2B (sakurasui, formato sherpa-onnx): cache fissa da 384 posizioni e un
 *    prompt "vecchio" da 9 token, che il grafo converte da solo in quello da 6.
 *
 * Nessuna dipendenza da Android: si puo provare anche su una normale JVM.
 */
class CohereTranscriber(
  private val env: OrtEnvironment,
  private val layout: Layout,
  encoderPath: String,
  decoderPath: String,
  vocabFile: File,
  options: OrtSession.SessionOptions,
) : AutoCloseable {

  enum class Layout { NANO, SHERPA_2B }

  private val pieces: Array<ByteArray?>
  private val ids = HashMap<String, Int>()
  private val encoder: OrtSession
  private val decoder: OrtSession

  init {
    val lines = vocabFile.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }
    pieces = arrayOfNulls(lines.size)
    for (line in lines) {
      val sep = line.lastIndexOf(' ')
      val piece = line.substring(0, sep)
      val id = line.substring(sep + 1).toInt()
      ids[piece] = id
      pieces[id] = when {
        piece.startsWith("<|") || piece == "<unk>" || piece == "<pad>" -> null
        BYTE_PIECE.matches(piece) -> byteArrayOf(piece.substring(3, 5).toInt(16).toByte())
        else -> piece.replace('▁', ' ').toByteArray(Charsets.UTF_8)
      }
    }
    encoder = env.createSession(encoderPath, options)
    decoder = try {
      env.createSession(decoderPath, options)
    } catch (e: Throwable) {
      encoder.close()
      throw e
    }
  }

  override fun close() {
    encoder.close()
    decoder.close()
  }

  /**
   * [features]: log-mel normalizzato di nemo128, [128 x frames] per righe.
   * [valid]: frame effettivi (l'ultimo puo essere riempimento).
   */
  fun transcribe(features: FloatArray, frames: Int, valid: Int, language: String): String {
    val mels = features.size / frames
    val seconds = valid / 100
    // Tetto di sicurezza: il parlato veloce sta sotto i 10 token al secondo.
    // Evita che su rumore o musica il decoder ripeta la stessa frase all'infinito.
    val limit = 24 + seconds * 12
    val out = ByteArrayOutputStream()
    val tokens = when (layout) {
      Layout.NANO -> runNano(features, mels, frames, valid, language, limit)
      Layout.SHERPA_2B -> runSherpa(features, mels, frames, valid, language, limit)
    }
    for (t in tokens) pieces[t]?.let { out.write(it) }
    return out.toString("UTF-8").trim()
  }

  private fun runNano(
    features: FloatArray, mels: Int, frames: Int, valid: Int, language: String, limit: Int,
  ): List<Int> {
    val prompt = longArrayOf(
      id("▁"), id("<|startofcontext|>"), id("<|startoftranscript|>"),
      id("<|pnc|>"), id("<|verbatim|>"), id("<|$language|>"),
    )
    val encoded = floats(features, 1, mels.toLong(), frames.toLong()).use { audio ->
      longs(longArrayOf(valid.toLong()), 1).use { len ->
        encoder.run(mapOf("audio_signal" to audio, "length" to len), setOf("encoder_embeddings", "encoder_mask"))
      }
    }
    return encoded.use { enc ->
      val fixed = mapOf(
        "encoder_embeddings" to enc.tensor("encoder_embeddings"),
        "encoder_mask" to enc.tensor("encoder_mask"),
      )
      greedy(prompt, minOf(limit, NANO_POSITIONS - prompt.size)) { input, previous, _ ->
        val empty = if (previous == null) floats(FloatArray(0), 8, 1, 0, 512) else null
        try {
          longs(input, 1, input.size.toLong()).use { t ->
            decoder.run(
              fixed + mapOf("input_ids" to t, "decoder_mems" to (empty ?: previous!!.tensor("decoder_hidden_states"))),
            )
          }
        } finally {
          empty?.close()
        }
      }
    }
  }

  private fun runSherpa(
    features: FloatArray, mels: Int, frames: Int, valid: Int, language: String, limit: Int,
  ): List<Int> {
    // Questo encoder non riceve la durata: il riempimento finale va tolto prima.
    val trimmed = FloatArray(mels * valid)
    for (m in 0 until mels) System.arraycopy(features, m * frames, trimmed, m * valid, valid)

    // Del prompt da 9 il grafo legge solo la posizione 3 (lingua) e la 6 (8 = "clean", altro = "verbatim").
    val prompt = LongArray(9)
    prompt[3] = id("<|$language|>")
    prompt[6] = id("<|noitn|>")

    val encoded = floats(trimmed, 1, mels.toLong(), valid.toLong()).use { encoder.run(mapOf("mel" to it)) }
    return encoded.use { enc ->
      val fixed = mapOf("cross_k" to enc.tensor("cross_k"), "cross_v" to enc.tensor("cross_v"))
      greedy(prompt, minOf(limit, SHERPA_POSITIONS - 6)) { input, previous, offset ->
        val empty = if (previous == null) floats(FloatArray(8 * 8 * SHERPA_POSITIONS * 128), 8, 1, 8, SHERPA_POSITIONS.toLong(), 128) else null
        try {
          longs(input, 1, input.size.toLong()).use { t ->
            longs(longArrayOf(offset.toLong())).use { o ->
              decoder.run(
                fixed + mapOf(
                  "tokens" to t,
                  "offset" to o,
                  "self_k" to (empty ?: previous!!.tensor("out_self_k")),
                  "self_v" to (empty ?: previous!!.tensor("out_self_v")),
                ),
              )
            }
          }
        } finally {
          empty?.close()
        }
      }
    }
  }

  /**
   * Decodifica greedy. La cache resta nella memoria di ONNX Runtime: il
   * risultato di ogni passo rimane aperto finche il successivo non l'ha usato.
   */
  private fun greedy(
    prompt: LongArray, maxTokens: Int,
    step: (input: LongArray, previous: OrtSession.Result?, offset: Int) -> OrtSession.Result,
  ): List<Int> {
    val end = id("<|endoftext|>").toInt()
    val tokens = ArrayList<Int>()
    var previous: OrtSession.Result? = null
    var input = prompt
    var offset = 0
    try {
      while (tokens.size < maxTokens) {
        val result = step(input, previous, offset)
        previous?.close()
        previous = result
        offset += input.size

        val token = argmax(result.tensor("logits").floatBuffer)
        if (token == end) break
        tokens.add(token)
        input = longArrayOf(token.toLong())
      }
    } finally {
      previous?.close()
    }
    return tokens
  }

  private fun id(piece: String): Long =
    (ids[piece] ?: throw IllegalStateException("Il vocabolario non contiene $piece.")).toLong()

  private fun argmax(logits: FloatBuffer): Int {
    var best = 0
    var bestValue = Float.NEGATIVE_INFINITY
    for (i in 0 until logits.remaining()) {
      val v = logits.get(i)
      if (v > bestValue) { bestValue = v; best = i }
    }
    return best
  }

  private fun floats(data: FloatArray, vararg shape: Long): OnnxTensor {
    val buffer = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    buffer.put(data)
    buffer.rewind()
    return OnnxTensor.createTensor(env, buffer, shape)
  }

  private fun longs(data: LongArray, vararg shape: Long): OnnxTensor =
    OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)

  private fun OrtSession.Result.tensor(name: String): OnnxTensor = get(name).get() as OnnxTensor

  private companion object {
    const val NANO_POSITIONS = 512
    const val SHERPA_POSITIONS = 384
    val BYTE_PIECE = Regex("<0x[0-9A-Fa-f]{2}>")
  }
}
