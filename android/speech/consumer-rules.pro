# JNA binds org.vosk.LibVosk natives by reflection.
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**
# JNA direct mapping resolves the C symbol from the method name.
-keepclasseswithmembernames class local.yajarvis.speech.vosk.VoskAccept { native <methods>; }
