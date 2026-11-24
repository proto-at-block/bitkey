# Class names are obfuscated unless a rule below keeps them, and Bugsnag and Datadog only deobfuscate
# stack traces. Code that puts a class name in a log or error message (`x::class.simpleName`) needs a
# rule here, or an explicit name instead.

# UI models, screens and sheets derive their navigation key from the class name, and the "Screen"
# log tag feeds a Datadog dashboard. Keeping the names stops R8 from merging two of these classes
# into one (which would collide their keys) while still letting it shrink and optimize members.
-keepnames class * implements build.wallet.ui.model.Model
-keepnames class * implements bitkey.ui.framework.Screen
-keepnames class * implements bitkey.ui.framework.Sheet

# Log and error messages name these types: the worker that failed, the current account type, the
# hardware confirmation or interaction that was unexpected, and the cloud backup health status.
-keepnames class * implements build.wallet.worker.AppWorker
-keepnames class * implements build.wallet.bitkey.account.Account
-keepnames class * implements build.wallet.nfc.platform.ConfirmationResult
-keepnames class * implements build.wallet.nfc.platform.HardwareInteraction
-keepnames class * implements build.wallet.cloud.backup.health.AppKeyBackupStatus
-keepnames class * implements build.wallet.cloud.backup.health.EekBackupStatus

# UniFFI bindings for core-ffi and firmware-ffi. JNA binds the native library by method name,
# reads Structure fields by name, and calls Callback methods reflectively. Class names are kept so
# NFC command names stay readable in logs.
-keepnames class build.wallet.rust.**
-keep class build.wallet.rust.** implements com.sun.jna.Library { *; }
-keep class build.wallet.rust.** extends com.sun.jna.Structure { *; }
-keep class build.wallet.rust.** implements com.sun.jna.Callback { *; }

# Exceptions are often interpolated into log messages ("failed with error: $cause") and reported
# as Datadog span tags. Bugsnag and Datadog only deobfuscate stack traces, not strings, so keep
# exception class names readable.
-keepnames class * extends java.lang.Throwable

# Needed for Google Drive access
-keep class * extends com.google.api.client.json.GenericJson { *; }
-keep class com.google.api.services.drive.** { *; }
-keepclassmembers class * {
  @com.google.api.client.util.Key <fields>;
}

# keep bdk classes
-keep class com.sun.jna.** { *; }
-keep interface build.wallet.nfc.transaction.NfcTransaction { *; }
-keep class org.bitcoindevkit.** { *; }
-keep class uniffi.bdk.** { *; }
-keep class uniffi.actionproof.** { *; }

# These should hypothetically be kept already by rules added by the serialization lib, but some models were still failing
-keep @kotlinx.serialization.Serializable class *
-keep class kotlin.Unit {*;}

# R8 kept trying to optimize this out.
-keep class bitkey.verification.TxVerificationDaoImpl { *; }

# These had to be added when jna was added to the keep list. When R8 evaluates it's input, it will
# give an error if it comes across existing missing classes. If you aren't missing dependencies, this
# is usually expected and we can tell R8 not to warn for them
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window

# These rules preserve line numbers to assist in stack trace interpreting later while keeping file names obfuscated
-keepattributes SourceFile,LineNumberTable
# Required for JNA @Structure.FieldOrder on UniFFI bindings.
-keepattributes RuntimeVisibleAnnotations
-renamesourcefileattribute SourceFile

# Needed for Emergency Exit Kit PDF generation (by virtue of com.tom_roush.pdfbox dependency)
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.gemalto.jp2.JP2Encoder
