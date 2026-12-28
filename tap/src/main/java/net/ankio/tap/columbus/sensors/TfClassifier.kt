package net.ankio.tap.columbus.sensors

import org.tensorflow.lite.Interpreter

/**
 * TensorFlow Lite 分类抽象；子类装载具体 .tflite 并实现 [predict]。
 * （原 columbus GestureSensor TfClassifier）
 */
open class TfClassifier {

    /** 默认空实现；由 [TapTfClassifier] 覆盖。 */
    open fun predict(input: ArrayList<Float>, size: Int): ArrayList<ArrayList<Float>> =
        ArrayList()

    /** 旧版扁平输入拓扑（model 11）。 */
    protected fun predict11(
        interpreter: Interpreter,
        input: ArrayList<Float>,
        size: Int,
    ): ArrayList<ArrayList<Float>> {
        val inputArray = FloatArray(input.size)
        for (i in 0 until input.size) {
            inputArray[i] = input[i]
        }
        val inputMap = HashMap<Int, Array<FloatArray>>()
        inputMap[0] = Array(1) { FloatArray(size) }
        interpreter.runForMultipleInputsOutputs(arrayOf<Any>(inputArray), inputMap.toMap())
        val firstOutput = inputMap[0] as Array<FloatArray>
        val output = ArrayList<ArrayList<Float>>()
        val outputInner = ArrayList<Float>()
        for (i in 0 until size) {
            outputInner.add(firstOutput[0][i])
        }
        output.add(outputInner)
        return output
    }

    /** 模型 12 的输入张量形状为 [1, N, 1, 1]。 */
    protected fun predict12(
        mInterpreter: Interpreter,
        input: ArrayList<Float>,
        size: Int,
    ): ArrayList<ArrayList<Float>> {
        val inputArray = arrayOf(Array(input.size) { i -> arrayOf(floatArrayOf(input[i])) })
        val output = arrayOf(FloatArray(size))
        mInterpreter.runForMultipleInputsOutputs(arrayOf<Any>(inputArray), mapOf(0 to output))
        return arrayListOf(ArrayList(output[0].asList()))
    }
}
