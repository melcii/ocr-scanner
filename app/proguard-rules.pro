# ML Kit discovers its components by reflection (class name from the manifest, then the
# no-arg constructor). R8 full mode strips those constructors unless they are kept.
-keep class * implements com.google.firebase.components.ComponentRegistrar { public <init>(); }
-keepclassmembers class com.google.mlkit.**.*Registrar { public <init>(); }
-keep class com.google.mlkit.common.internal.MlKitInitProvider { public <init>(); }
