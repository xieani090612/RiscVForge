-keep class dev.riscvforge.app.** { *; }
-keepattributes *Annotation*
# Process.pid() 通过反射调用（android.jar stub 没有该方法）
-keepclassmembers class java.lang.Process {
    public long pid();
}
