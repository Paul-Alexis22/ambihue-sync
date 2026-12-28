# R8 / ProGuard rules for AmbiHue Sync

# Strip debug/verbose/info Logcat calls in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Android hidden API reflection used in TvInfo.model
-dontwarn android.os.SystemProperties

# BouncyCastle optional desktop/JNDI/JCE/JSSE classes not present on Android
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.lang.invoke.**
-dontwarn java.lang.management.**
-dontwarn sun.misc.**

# Keep BouncyCastle DTLS PSK classes accessed reflectively or via provider machinery
-keep class org.bouncycastle.tls.** { *; }
-keep class org.bouncycastle.crypto.modes.GCMBlockCipher { *; }
-keep class org.bouncycastle.crypto.engines.AESEngine { *; }
-keep class org.bouncycastle.crypto.digests.SHA256Digest { *; }
-keep class org.bouncycastle.crypto.digests.SHA384Digest { *; }
