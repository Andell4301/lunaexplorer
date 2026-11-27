package com.lunaexplorer.app

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.media.RingtoneManager
import android.net.Uri
import android.provider.MediaStore
import android.provider.Settings
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.IntentCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class RingtonePickerTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun alarmPicker() = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
        .setClass(ApplicationProvider.getApplicationContext<Context>(), RingtonePickerActivity::class.java)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)

    @Test fun selectingSilentReturnsAnExplicitNullSoundToTheAlarmApp() {
        ActivityScenario.launchActivityForResult<RingtonePickerActivity>(alarmPicker()).use { scenario ->
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Silent").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Silent").performClick()
            compose.onNodeWithText("Use sound").performClick()
            val result = scenario.result
            assertEquals(Activity.RESULT_OK, result.resultCode)
            val data = requireNotNull(result.resultData)
            assertTrue(data.hasExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI))
            assertNull(IntentCompat.getParcelableExtra(data, RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java))
        }
    }

    @Test fun acceptingTheDefaultAlarmReturnsItsSymbolicUri() {
        val intent = alarmPicker().putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
        ActivityScenario.launchActivityForResult<RingtonePickerActivity>(intent).use { scenario ->
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Use sound").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Silent").assertDoesNotExist()
            compose.onNodeWithText("Use sound").performClick()
            val result = scenario.result
            assertEquals(Activity.RESULT_OK, result.resultCode)
            val data = requireNotNull(result.resultData)
            assertEquals(Settings.System.DEFAULT_ALARM_ALERT_URI,
                IntentCompat.getParcelableExtra(data, RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java))
        }
    }

    @Test fun anExistingInstalledToneMatchesTheCatalogDespiteCanonicalMetadata() {
        val uri = Uri.parse("content://media/internal/audio/media/19")
        Robolectric.buildContentProvider(AlarmCatalog::class.java).create(MediaStore.AUTHORITY)
        val request = alarmPicker()
            .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, uri)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, false)
        ActivityScenario.launchActivityForResult<RingtonePickerActivity>(request).use { scenario ->
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Chimes").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Default").assertDoesNotExist()
            compose.onNodeWithText("Use sound").performClick()
            val data = requireNotNull(scenario.result.resultData)
            val canonical = uri.buildUpon().appendQueryParameter("title", "Chimes").build()
            assertEquals(canonical,
                IntentCompat.getParcelableExtra(data, RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java))
        }
    }

    @Test fun aCallerSuppliedPrivateUriCannotBeOpenedAsAPreview() {
        val privateUri = Uri.parse("content://com.lunaexplorer.app.stream/private")
        val request = SoundPickerRequest(alarmPicker().putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, privateUri))
        val choice = request.choices(emptyList()).single { it.uri == privateUri }
        assertNull(choice.preview)
    }

    @Test fun reopensAPrimaryVolumeSoundFromAndroidsCombinedCatalog() {
        val primary = Uri.parse("content://media/external_primary/audio/media/19?title=Imported")
        val internal = Uri.parse("content://media/internal/audio/media/19")
        val external = Uri.parse("content://media/external/audio/media/19")
        val request = SoundPickerRequest(alarmPicker().putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, primary))
        val choices = request.choices(listOf(
            SoundChoice("internal", "Chimes", internal, internal),
            SoundChoice("imported", "Imported", external, external),
        ))
        assertEquals("imported", request.initial(choices))
    }

    class AlarmCatalog : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?,
            sortOrder: String?): Cursor = MatrixCursor(requireNotNull(projection)).apply {
            if (uri == MediaStore.Audio.Media.INTERNAL_CONTENT_URI && selection?.contains(MediaStore.Audio.Media.IS_ALARM) == true) {
                addRow(projection.map { column ->
                    when (column) {
                        MediaStore.Audio.Media._ID -> 19L
                        MediaStore.Audio.Media.TITLE -> "Chimes"
                        else -> "chimes"
                    }
                })
            }
        }
        override fun canonicalize(uri: Uri): Uri = uri.buildUpon().appendQueryParameter("title", "Chimes").build()
        override fun getType(uri: Uri): String = "audio/ogg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0
    }
}
