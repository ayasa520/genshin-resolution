# Invoked by class name through /system/bin/app_process under Root.
-keep class io.rikka.genshinresolution.PixelWorker {
    public static void main(java.lang.String[]);
}
-keep class io.rikka.genshinresolution.GradeWorker {
    public static void main(java.lang.String[]);
}

# Instantiated by Shizuku UserService via reflection and AIDL.
-keep class io.rikka.genshinresolution.ShizukuFileService {
    public <init>();
    public *;
}
-keep class io.rikka.genshinresolution.IFileWorker { *; }
-keep class io.rikka.genshinresolution.IFileWorker$* { *; }

# Keep Shizuku API & Provider classes.
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
