# For isolated Diagnostic experiments only. No Release variant references this file.
# WorkManager persists class names. DaggerWorkerFactory also looks up the public two-arg constructor.
-keep class com.myAllVideoBrowser.** extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keepnames class androidx.work.WorkerParameters
-keepnames class com.myAllVideoBrowser.data.local.room.AppDatabase
-keep class com.myAllVideoBrowser.data.local.room.AppDatabase_Impl { public <init>(); }

# Rust/Go use exported JNI names. FFmpegKit calls these four Java methods by name from JNI.
-keepclasseswithmembers class com.myAllVideoBrowser.** { native <methods>; }
-keep class com.antonkarpenko.ffmpegkit.FFmpegKitConfig {
    native <methods>;
    static void log(long, int, byte[]);
    static void statistics(long, int, float, float, long, double, double, double);
    static int safOpen(int);
    static int safClose(int);
}
-keep class com.antonkarpenko.ffmpegkit.AbiDetect { native <methods>; }
-keepattributes RuntimeVisibleAnnotations,RuntimeInvisibleAnnotations,AnnotationDefault,Signature,InnerClasses,EnclosingMethod
-keepclasseswithmembers class com.myAllVideoBrowser.** {
    @android.webkit.JavascriptInterface public <methods>;
}

# Gson fields and enum names are an on-disk API across versions, including import rollback.
-keepnames @interface com.google.gson.annotations.SerializedName
-keepnames class com.google.gson.reflect.TypeToken
-keep class com.myAllVideoBrowser.** extends com.google.gson.reflect.TypeToken { <init>(...); }
-keep class com.myAllVideoBrowser.data.local.room.entity.** { *; }
-keep class com.myAllVideoBrowser.data.local.GeneratedProxyCreds { *; }
-keep class com.myAllVideoBrowser.data.local.model.BrowserSessionTab { *; }
-keep class com.myAllVideoBrowser.data.local.model.Proxy { *; }
-keep enum com.myAllVideoBrowser.data.local.model.ProxyType { *; }
-keep class com.myAllVideoBrowser.util.CookieProfileStore$* { *; }
-keep class com.myAllVideoBrowser.util.downloaders.custom_downloader.CustomFileDownloader$RangeLayout* { *; }
-keep class com.myAllVideoBrowser.ui.main.home.browser.detectedVideos.SiteDetectionRules$Rule* { *; }
# Keep the generic declaration referenced by the parseList TypeToken template.
# Actual inlined calls also have concrete tokens which are compared independently.
-keep class com.myAllVideoBrowser.migration.MigrationArchiveCodec {
    private java.util.List parseList(byte[], java.lang.String);
}
-keep class com.myAllVideoBrowser.migration.MigrationManifest { *; }
-keep class com.myAllVideoBrowser.migration.MigrationPayloadDescriptor { *; }
-keep class com.myAllVideoBrowser.migration.PreferenceEntry { *; }
-keep class com.myAllVideoBrowser.migration.BrowserSessionSnapshot { *; }
-keep class com.myAllVideoBrowser.migration.MigrationPackageInfo { *; }
-keep class com.myAllVideoBrowser.migration.MigrationReport { *; }
-keep class com.myAllVideoBrowser.migration.MigrationImportJournalRecord { *; }
-keep class com.myAllVideoBrowser.migration.MigrationRollbackData { *; }
-keep class com.myAllVideoBrowser.migration.MigrationRollbackIntegrity { *; }
-keep enum com.myAllVideoBrowser.migration.MigrationImportState { *; }
-keep enum com.myAllVideoBrowser.migration.MigrationStage { *; }
