package io.takasoft.tanukidownloader

import android.app.Instrumentation
import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.os.SystemClock
import androidx.test.runner.AndroidJUnitRunner
import java.io.File

/**
 * Runs the app in English while it is tested, because the tests look for English texts. The device keeps its language.
 * Before Android 13 an app can't have its own, so an older device has to be in English itself.
 */
class EnglishTestRunner : AndroidJUnitRunner() {
    override fun onStart() {
        AppLanguage.useEnglish(this)
        super.onStart()
    }

    override fun finish(resultCode: Int, results: Bundle?) {
        AppLanguage.restore(this)
        super.finish(resultCode, results)
    }
}

/** The app's own language, as Android's settings set it. */
internal object AppLanguage {
    private const val ENGLISH = "en-US"

    /** The user's own choice during the tests. Some of them kill the app, so the next run may have to put it back. */
    private fun note(context: Context) = File(context.noBackupFilesDir, "language-before-tests")

    fun useEnglish(instrumentation: Instrumentation) {
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 33) {
            val note = note(context)
            if (!note.exists()) note.writeText(context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags())
            set(context, ENGLISH)
        } else {
            check(current(context) == "en") { "Before Android 13 the device tests need a device whose language is English." }
        }
    }

    fun restore(instrumentation: Instrumentation) {
        val note = note(instrumentation.targetContext).takeIf { it.exists() } ?: return
        if (Build.VERSION.SDK_INT >= 33) set(instrumentation.targetContext, note.readText())
        note.delete()
    }

    /** Sets the language to [tag], or with an empty one to the device's, and waits until the app has it. */
    fun set(context: Context, tag: String) {
        if (Build.VERSION.SDK_INT < 33) return
        context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
        val end = SystemClock.elapsedRealtime() + 20_000
        while (tag.isNotEmpty() && current(context) != tag.substringBefore('-')) {
            check(SystemClock.elapsedRealtime() < end) { "The app stayed in ${current(context)} instead of $tag." }
            SystemClock.sleep(50)
        }
    }

    private fun current(context: Context) = context.applicationContext.resources.configuration.locales[0].language
}
