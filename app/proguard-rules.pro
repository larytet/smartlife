# kotlinx.serialization keeps its generated serializers via the library's consumer rules.

# BouncyCastle TLS (used for the TLS-PSK server in AP-mode provisioning) loads some classes reflectively.
# Keep all of BouncyCastle: the TLS code instantiates crypto classes by name, and a shrunk build would only fail at runtime.
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.**

# Tuya App SDK (closed source; it reflects on its own classes and on fastjson)
-keep class com.thingclips.**{*;}
-dontwarn com.thingclips.**
-keep class com.alibaba.fastjson.**{*;}
-dontwarn com.alibaba.fastjson.**
-keep class com.alibaba.**{*;}
-dontwarn com.alibaba.**
-keep class okhttp3.**{*;}
-dontwarn okhttp3.**
-dontwarn okio.**
# Please add these rules to your existing keep rules in order to suppress warnings.
# This is generated automatically by the Android Gradle plugin.
-dontwarn com.google.gson.JsonArray
-dontwarn com.google.gson.JsonElement
-dontwarn com.google.gson.JsonNull
-dontwarn com.google.gson.JsonObject