-keep public class cn.mxecy.gtools.MainActivity { public <init>(); }
-keep public class cn.mxecy.gtools.ShortcutService { public <init>(); }
-keep public class cn.mxecy.gtools.TaskService { public <init>(); }
-keep interface dev.executor.core.ShellRuntime { *; }
-keepattributes *Annotation*
-dontobfuscate
# 只使用 WebKit 的文档启动脚本和消息通道。不打包未引用的组件。
-dontwarn androidx.annotation.**
-dontwarn androidx.core.**
-dontwarn org.jspecify.annotations.**
