# kotlinx.serialization: keep generated serializers for our models.
-keepclassmembers class ca.pillion.** {
    *** Companion;
}
-keepclasseswithmembers class ca.pillion.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn org.slf4j.**
