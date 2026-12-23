# 仅裁剪第三方库中未使用的类（主要是 BouncyCastle 几千个未用算法类与 ZXing 解码器），
# 解决 Android 4.1～4.4 Dalvik dexopt 8 MB LinearAlloc 溢出导致的「安装失败（INSTALL_FAILED_DEXOPT）」。
# 不做混淆、不做激进优化，完整保留所有 OpenHC 自身类与方法，确保日志堆栈可读且反射安全。
-dontobfuscate
-dontoptimize

# 完整保留本应用、协议核心与平台层的全部类、接口、枚举和成员
-keep class io.github.gcbond.openhc.** { *; }
-keep interface io.github.gcbond.openhc.** { *; }
-keep enum io.github.gcbond.openhc.** { *; }

# 保留 Kotlin / Coroutines / MultiDex 运行时反射依赖
-keep class kotlin.Metadata { *; }
-keep class kotlinx.coroutines.** { *; }
-keepclassmembers class kotlinx.coroutines.** { *; }
-keep class androidx.multidex.** { *; }

# 忽略第三方库及隐藏接口反射中未使用的可选依赖告警
-dontwarn org.bouncycastle.**
-dontwarn kotlinx.coroutines.**
-dontwarn kotlin.**
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.**
-dontwarn libcore.io.**
-dontwarn android.os.SystemProperties
-dontwarn android.bluetooth.IBluetooth
