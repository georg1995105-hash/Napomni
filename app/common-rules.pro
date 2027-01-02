# Room discovers the generated WorkManager database and invokes its no-arg
# constructor by reflection during AndroidX Startup, before the first activity.
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keepnames class androidx.work.impl.WorkDatabase
# WorkManager persists this name and recreates the worker after process death.
-keep class pro.veor.d3reminder.CommonWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
