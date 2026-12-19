# Keep reflection-invoked VPN core bindings (sing-box libbox, Xray libv2ray, MASQUE gomobile, AmneziaWG/WireGuard)
-keep class io.nekohasekai.libbox.** { *; }
-keep class libv2ray.** { *; }
-keep class mobile.** { *; }
-keep class go.** { *; }
-keep class org.amnezia.awg.** { *; }
-keep class com.wireguard.** { *; }
-keep class com.getkeepsafe.relinker.** { *; }
-keep class com.example.core.** { *; }
-keep class com.example.widget.** { *; }

# Suppress missing-class warnings for optional gomobile cores not bundled in the current build
-dontwarn io.nekohasekai.libbox.**
-dontwarn libv2ray.**
-dontwarn mobile.**
-dontwarn go.**
-dontwarn org.amnezia.awg.**
-dontwarn com.wireguard.**
-dontwarn com.getkeepsafe.relinker.**

# Keep Kotlin metadata & Moshi/Room models
-keepattributes RuntimeVisibleAnnotations,Signature,InnerClasses,EnclosingMethod
-keep class com.example.data.model.** { *; }
-keep class com.example.data.local.** { *; }
