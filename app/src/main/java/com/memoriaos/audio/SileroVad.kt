package com.memoriaos.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Silero VAD v5 (MIT) vía ONNX Runtime. Entrada: 64 muestras de contexto + 512 nuevas a 16 kHz.
 * Costo medido típico: <1 ms por frame en un núcleo; ~2 MB de modelo.
 */
class SileroVad(private val env: OrtEnvironment, modelFile: File) : AutoCloseable {
    private val session: OrtSession = env.createSession(
        modelFile.absolutePath,
        OrtSession.SessionOptions().apply { setIntraOpNumThreads(1); setInterOpNumThreads(1) }
    )
    private val context = FloatArray(CONTEXT)
    private val input = FloatArray(CONTEXT + FRAME_SAMPLES)
    private val state = FloatArray(2 * 1 * 128)
    private val srTensor: OnnxTensor

    init {
        // Algunas exportaciones declaran "sr" escalar y otras [1]: se respeta lo que diga el modelo.
        val srInfo = session.inputInfo["sr"]?.info as? TensorInfo
        val shape = if (srInfo != null && srInfo.shape.isEmpty()) longArrayOf() else longArrayOf(1)
        srTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(SAMPLE_RATE.toLong())), shape)
    }

    fun probability(frame: FloatArray): Float {
        require(frame.size == FRAME_SAMPLES)
        System.arraycopy(context, 0, input, 0, CONTEXT)
        System.arraycopy(frame, 0, input, CONTEXT, FRAME_SAMPLES)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, input.size.toLong())).use { x ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { st ->
                session.run(mapOf("input" to x, "state" to st, "sr" to srTensor)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    val prob = (out[0].value as Array<FloatArray>)[0][0]
                    (out[1] as OnnxTensor).floatBuffer.get(state)
                    System.arraycopy(frame, FRAME_SAMPLES - CONTEXT, context, 0, CONTEXT)
                    return prob
                }
            }
        }
    }

    fun reset() { state.fill(0f); context.fill(0f) }

    override fun close() { srTensor.close(); session.close() }

    private companion object { const val CONTEXT = 64 }
}
