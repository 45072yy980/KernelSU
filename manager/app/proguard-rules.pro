# Protobuf
-shrinkunusedprotofields

# Commons-compress
-dontwarn com.github.luben.zstd.**

# ===== Built-in Shizuku (ported from FolkPatch) =====
# app_process launches the server entry by hardcoded class-name string;
# R8 must not rename or strip any of these, otherwise the server exits instantly
# with ClassNotFoundException in release builds.
-keep class rikka.parcelablelist.ParcelableListSlice { *; }
-keep class rikka.shizuku.server.** { *; }
-keep class moe.shizuku.server.** { *; }
-keep class moe.shizuku.api.BinderContainer { *; }
# ServiceStarter is launched by app_process via a hardcoded class-name string in
# the generated user-service command; obfuscating it breaks UserService launch.
-keep class moe.shizuku.starter.** { *; }
-keep class moe.shizuku.common.util.** { *; }
-keep class rikka.rish.** { *; }
-keep class rikka.hidden.compat.** { *; }

# Manager-side Shizuku bridge (provider/receiver/permission activity are
# referenced by the manifest and by the server via hardcoded class names)
-keep class me.diksu.ultra.shizuku.ShizukuManagerProvider { *; }
-keep class me.diksu.ultra.shizuku.ShizukuReceiver { *; }
-keep class me.diksu.ultra.shizuku.ShizukuPermissionActivity { *; }

# ShizukuShell 通过反射调用 Shizuku.newProcess（13.1.5 里是 private）
-keep class rikka.shizuku.Shizuku { *; }
-keep class rikka.shizuku.ShizukuRemoteProcess { *; }

# ===== 语言包示例导出 =====
# LanguagePackExporter 反射枚举 R.string 的全部字段来生成示例语言包。
# R8 会把「没有代码直接引用」的 R 字段删掉/内联，反射就遍历不到了，
# 导出的示例会缺词条 —— 而缺词条在界面上完全看不出来。所以整个 R 都留着。
-keep class **.R { *; }
-keep class **.R$* { *; }

# ===== Natives UID policy JNI payloads =====
# jni.cc builds these by hard-coded class name; R8 renaming them makes
# FindClass fail on startup (getSuperuserCount is called from MainActivity).
-keep class me.diksu.ultra.Natives$UidPolicyEntry { *; }
-keep class me.diksu.ultra.Natives$UidPolicySnapshot { *; }
