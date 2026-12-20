# R8 rules for Push & Swirl (release builds: isMinifyEnabled = true).
#
# The app is open source; R8 is on to meet Google Play's code optimization requirement
# (shrinking, optimization and obfuscation). Play de-obfuscates crash reports with the
# mapping.txt that AGP puts into the App Bundle.
#
# R8KeepRulesTest (./gradlew testReleaseUnitTest) checks these rules against the release mapping.

# Readable line numbers in crash stack traces.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Gson reads and writes these classes by reflection: field names are the JSON keys of
# sessions.json, the prefs entries and the export format (FORMAT.md). Keep every field under its
# source name, and the constructors (Gson falls back to them for classes with a no-args one).
# Gson's own bundled rules keep generic signatures and TypeToken subclasses.
-keep @org.kreatrix.pushswirl.Persisted class * {
    <fields>;
    <init>(...);
}

# Enum constant names are stored as text (prefs: theme_mode, depth_unit, sound modes, auto-export
# interval; size ids such as "SMALL"; tag and size colors in exports) and read back with valueOf()
# or by comparing name. Keep them unrenamed so stored values still match after an update.
-keepclassmembers enum org.kreatrix.pushswirl.** {
    <fields>;
}
