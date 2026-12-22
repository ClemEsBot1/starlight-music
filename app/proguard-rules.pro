# kotlinx.serialization ships its own R8 rules; keep our models' serializers explicitly as a safety net.
-keep,includedescriptorclasses class dev.starlight.music.**$$serializer { *; }
-keepclassmembers class dev.starlight.music.** { *** Companion; kotlinx.serialization.KSerializer serializer(...); }

# ONNX Runtime is called from native code by name.
-keep class ai.onnxruntime.** { *; }
