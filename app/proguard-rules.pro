# ScreenCast
# Le cœur AirPlay (C, JNI) appelle les méthodes de UxPlayEngine par leur nom : on les garde telles quelles.
-keep class com.screencast.tv.UxPlayEngine { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# Version publiée : supprime les journaux de diagnostic (verbose, debug, info) à la compilation.
# Les avertissements et erreurs restent, sans adresse de vidéo ni d'appareil.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static boolean isLoggable(java.lang.String, int);
}
