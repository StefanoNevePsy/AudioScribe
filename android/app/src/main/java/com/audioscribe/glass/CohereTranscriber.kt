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
 *  - 2B (sakurasui, formato sherpa-onnx): del decoder originale usiamo solo i
 *    pesi. Il suo grafo teneva una cache fissa e la ricopiava per intero, con
 *    tutto l'audio, a ogni token: assets/asr/cohere-2b-decoder.onnx e lo stesso
 *    calcolo senza quelle copie (stesso testo, meta del tempo per token).
 *
 * Nessuna dipendenza da Android: si puo provare anche su una normale JVM.
 */
class CohereTranscriber(
  private val env: OrtEnvironment,
  private val layout: Layout,
  encoderPath: String,
  decoderPath: String,
  vocabFile: File,
  encoderOptions: OrtSession.SessionOptions,
  decoderOptions: OrtSession.SessionOptions,
) : AutoCloseable {

  enum class Layout { NANO, FULL_2B }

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
    encoder = env.createSession(encoderPath, encoderOptions)
    decoder = try {
      env.createSession(decoderPath, decoderOptions)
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
   * [clean]: il modello toglie da solo esitazioni e false partenze.
   */
  fun transcribe(features: FloatArray, frames: Int, valid: Int, language: String, clean: Boolean): String {
    val mels = features.size / frames
    val seconds = valid / 100
    // Tetto di sicurezza: il parlato veloce sta sotto i 10 token al secondo.
    // Evita che su rumore o musica il decoder ripeta la stessa frase all'infinito.
    val limit = 24 + seconds * 12
    val out = ByteArrayOutputStream()
    val tokens = when (layout) {
      Layout.NANO -> runNano(features, mels, frames, valid, language, clean, limit)
      Layout.FULL_2B -> run2B(features, mels, frames, valid, language, clean, limit)
    }
    for (t in tokens) pieces[t]?.let { out.write(it) }
    return out.toString("UTF-8").trim()
  }

  private fun runNano(
    features: FloatArray, mels: Int, frames: Int, valid: Int, language: String, clean: Boolean, limit: Int,
  ): List<Int> {
    val prompt = prompt(language, clean)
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
      greedy(prompt, minOf(limit, MAX_POSITIONS - prompt.size)) { input, previous ->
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

  private fun run2B(
    features: FloatArray, mels: Int, frames: Int, valid: Int, language: String, clean: Boolean, limit: Int,
  ): List<Int> {
    // Questo encoder non riceve la durata: il riempimento finale va tolto prima.
    val trimmed = FloatArray(mels * valid)
    for (m in 0 until mels) System.arraycopy(features, m * frames, trimmed, m * valid, valid)

    val cross = HashMap<String, OnnxTensor>()
    try {
      floats(trimmed, 1, mels.toLong(), valid.toLong()).use { mel ->
        encoder.run(mapOf("mel" to mel)).use { enc ->
          splitHeads(enc.tensor("cross_k"), "cross_k", cross)
          splitHeads(enc.tensor("cross_v"), "cross_v", cross)
        }
      }
      val prompt = prompt(language, clean)
      return greedy(prompt, minOf(limit, MAX_POSITIONS - prompt.size)) { input, previous ->
        val empty = if (previous == null) floats(FloatArray(0), 8, 1, 4, 0, 128) else null
        try {
          longs(input, 1, input.size.toLong()).use { t ->
            decoder.run(
              cross + mapOf(
                "ids" to t,
                "past_k" to (empty ?: previous!!.tensor("present_k")),
                "past_v" to (empty ?: previous!!.tensor("present_v")),
              ),
            )
          }
        } finally {
          empty?.close()
        }
      }
    } finally {
      cross.values.forEach { it.close() }
    }
  }

  /** [8 strati, 1, tempo, 8 teste x 128] -> un tensore [1, 8, tempo, 128] per strato, una volta sola per blocco. */
  private fun splitHeads(packed: OnnxTensor, name: String, into: HashMap<String, OnnxTensor>) {
    val time = packed.info.shape[2].toInt()
    val source = packed.floatBuffer
    val layer = FloatArray(time * 1024)
    val split = FloatArray(time * 1024)
    for (l in 0 until 8) {
      source.get(layer)
      for (t in 0 until time) for (h in 0 until 8) {
        System.arraycopy(layer, t * 1024 + h * 128, split, (h * time + t) * 128, 128)
      }
      into["${name}_$l"] = floats(split, 1, 8, time.toLong(), 128)
    }
  }

  private fun prompt(language: String, clean: Boolean) = longArrayOf(
    id("▁"), id("<|startofcontext|>"), id("<|startoftranscript|>"),
    id("<|pnc|>"), id(if (clean) "<|clean|>" else "<|verbatim|>"), id("<|$language|>"),
  )

  /**
   * Decodifica greedy. La cache resta nella memoria di ONNX Runtime: il
   * risultato di ogni passo rimane aperto finche il successivo non l'ha usato.
   */
  private fun greedy(
    prompt: LongArray, maxTokens: Int,
    step: (input: LongArray, previous: OrtSession.Result?) -> OrtSession.Result,
  ): List<Int> {
    val end = id("<|endoftext|>").toInt()
    val tokens = ArrayList<Int>()
    var previous: OrtSession.Result? = null
    var input = prompt
    try {
      while (tokens.size < maxTokens) {
        val result = step(input, previous)
        previous?.close()
        previous = result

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
    const val MAX_POSITIONS = 512
    val BYTE_PIECE = Regex("<0x[0-9A-Fa-f]{2}>")
  }
}
