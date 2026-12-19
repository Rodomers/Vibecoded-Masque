# Keep reflection-invoked VPN core bindings (sing-box libbox, Xray libv2ray, MASQUE gomobile, AmneziaWG/WireGuard)
-keep class io.nekohasekai.libbox.** { *; }
-keep class libv2ray.** { *; }
-keep class mobile.** { *; }
-keep class go.** { *; }
-keep class org.amnezia.awg.** { *; }
-keep class com.wireguard.** { *; }
-keep class com.getkeepsafe.relinker.** { *; }
-keep class okhttp3.internal.platform.** { *; }
-keep class com.example.core.** { *; }
-keep class com.example.vpn.** { *; }
-keep class com.example.widget.** { *; }

# Keep WorkManager workers & AndroidX ViewModels instantiated via reflection
-keep class com.example.data.subscription.SubscriptionSyncWorker { *; }
-keep class com.example.ui.MasqueViewModel { *; }
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}

# Suppress missing-class warnings for optional gomobile cores not bundled in the current build
-dontwarn io.nekohasekai.libbox.**
-dontwarn libv2ray.**
-dontwarn mobile.**
-dontwarn go.**
-dontwarn org.amnezia.awg.**
-dontwarn com.wireguard.**
-dontwarn com.getkeepsafe.relinker.**
-dontwarn okhttp3.internal.platform.**

# Keep Kotlin metadata & Moshi/Room models
-keep class kotlin.Metadata { *; }
-keepattributes RuntimeVisibleAnnotations,Signature,InnerClasses,EnclosingMethod,AnnotationDefault
-keep class com.example.data.model.** { *; }
-keep class com.example.data.local.** { *; }
