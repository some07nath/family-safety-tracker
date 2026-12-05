# Proguard rules for Family Safety Tracker

# Keep Room generated classes
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# Keep Google Play Services Location
-keep class com.google.android.gms.location.** { *; }
-keep interface com.google.android.gms.location.** { *; }

# Keep Paho MQTT Client
-keep class org.eclipse.paho.client.mqttv3.** { *; }
-dontwarn org.eclipse.paho.client.mqttv3.**

# Keep ZXing QR Scanner
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }

# Keep data models
-keepclassmembers class com.familysafety.tracker.data.model.** { *; }
-keepclassmembers class com.familysafety.tracker.data.local.** { *; }
