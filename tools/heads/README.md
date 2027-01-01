# How `app/src/main/assets/heads.tflite` is made

It only works on a Snapdragon 8 Elite Gen 5 (neural processor V81) and with the `qnn-runtime` version in `app/build.gradle.kts` (2.52.0). For another phone or version, make it again.

1. Download `yolov9_s_wholebody34_0100_1x3x640x640.onnx` (sha256 `af7985c6d8f0b7339c519f0ab0825e3670a89275b5c30a0ab6c790b3fe31a844`) from https://github.com/PINTO0309/YOLO/releases.
2. `pip install onnx2tf==2.6.9`, then `onnx2tf -i yolov9_s_wholebody34_0100_1x3x640x640.onnx -o out`. Take the `float32` file; on the PC it gives the same numbers as the original, to 0.001.
3. Translate it on the phone, in a test app with another `applicationId` and without the `excludes` of `libQnnHtpPrepare` and `libLiteRtCompilerPlugin`. This takes 15 s with the screen on. The option for the folder isn't in LiteRT's Kotlin, so it is set by its number:

```kotlin
val libs = context.applicationInfo.nativeLibraryDir
fun native(name: String, vararg types: Class<*>) = Environment::class.java.getMethod("access\$$name", *types)
val options = native("nativeCreateOptions").invoke(null) as Long
val add = native("nativeAddStringOption", Long::class.java, Int::class.java, String::class.java)
add.invoke(null, options, 0, libs) // the translator
add.invoke(null, options, 1, libs) // what runs the result
add.invoke(null, options, 18, folder.path) // where the result goes
val environment = Environment::class.java.constructors.first { it.parameterCount == 2 }
    .newInstance(native("nativeCreate", Long::class.java).invoke(null, options), null) as Environment
CompiledModel.create(file.path, CompiledModel.Options(Accelerator.NPU, Accelerator.CPU), environment)
```

4. The `.tflite` in that folder is the asset.

Why this one, measured 2026-12-27: S takes 5.4 ms on the phone. C has a better score (0.86 instead of 0.80 for heads) but takes 18 ms and misses heads that nearly fill the picture: 81 % of the test pictures instead of 87 %, and three heads that weren't there. DEIMv2-N falls into 8 pieces on the neural processor, takes 36 ms and finds nothing there. The app shows S the picture twice, see `SMALLER` in `Heads.kt`.
