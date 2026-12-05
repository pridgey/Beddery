# Beddery has no reflection-based serialization; the default Android rules are sufficient.
# Keep line numbers so crash reports stay readable.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Tent glow runs shell commands through Shizuku's process API, which it reaches by reflection.
-keep class rikka.shizuku.Shizuku { *; }
-keep class rikka.shizuku.ShizukuRemoteProcess { *; }
