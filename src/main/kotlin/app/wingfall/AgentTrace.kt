package app.wingfall

// Debug builds only. Pass action types, counters and resource IDs, never prompts or UI content.
internal fun traceStep(event: String) {
    if (BuildConfig.DEBUG) android.util.Log.d("WingfallSteps", event)
}
