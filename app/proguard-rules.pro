# kotlinx.serialization keeps its generated serializers via the library's consumer rules.

# BouncyCastle TLS (used for the TLS-PSK server in AP-mode provisioning) loads some classes reflectively.
# Keep all of BouncyCastle: the TLS code instantiates crypto classes by name, and a shrunk build would only fail at runtime.
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.**
