# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

-keep class com.remotetail.services.ShellService

# Android resolves an accessibility service by the component name in the manifest.
# Renaming it (or its members, which R8 does when they are only reached by
# reflection-free framework code) silently detaches the service from the
# accessibility settings list, so keep the whole package verbatim.
-keep class com.remotetail.a11y.** { *; }