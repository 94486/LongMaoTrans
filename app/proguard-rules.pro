# 保留原生桥接与 JNI 类
-keep class com.longmaotrans.app.engine.OcrEngine { *; }
-keepclasseswithmembers class * { native <methods>; }

# 预编译 libppocr_jni.so 的 JNI 桥接类（符号名固定）
-keep class com.hytrans.app.OcrEngine { *; }
