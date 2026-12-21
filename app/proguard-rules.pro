# Vocalload R8 keep rules
# v2.4 enabled minify; v2.6 fix: yt-dlp init unzips bundled binaries with
# commons-compress, which instantiates ZipExtraField impls (AsiExtraField
# etc.) reflectively. Without keeps R8 made them abstract/stripped ctors ->
# "AsiExtraField is not a concrete class" at downloader setup.
-keep class com.vocalload.app.** { *; }
-keep class com.yausername.** { *; }
-keep class io.github.junkfood02.** { *; }
-keep class org.apache.commons.** { *; }
-keep class org.tukaani.** { *; }
-dontwarn com.yausername.**
-dontwarn io.github.junkfood02.**
-dontwarn org.apache.commons.**
-dontwarn org.tukaani.**
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
