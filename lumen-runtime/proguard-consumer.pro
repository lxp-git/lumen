-keep class dev.lumen.** { *; }
-dontwarn dev.lumen.**
# JSR 305 annotations are compile-only; apps do not ship them.
-dontwarn javax.annotation.**
