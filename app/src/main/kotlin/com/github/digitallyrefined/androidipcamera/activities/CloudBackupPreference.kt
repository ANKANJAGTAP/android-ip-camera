package com.github.digitallyrefined.androidipcamera.activities

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import com.github.digitallyrefined.androidipcamera.R
import com.github.digitallyrefined.androidipcamera.helpers.CloudRecordings

internal fun bindCloudBackupPreference(preference: Preference, context: Context) {
    fun refresh() {
        preference.setSummary(if (CloudRecordings.enabled(context)) R.string.pref_cloud_backup_enabled else R.string.pref_cloud_backup_disabled)
    }
    refresh()
    preference.setOnPreferenceClickListener {
        val scroll = ScrollView(context)
        val fields = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
        }
        scroll.addView(fields)

        fun addField(label: Int, initial: String, secret: Boolean = false): EditText {
            val field = EditText(context).apply {
                id = android.view.View.generateViewId()
                setSingleLine()
                inputType = InputType.TYPE_CLASS_TEXT or if (secret) {
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
                } else {
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                setText(initial)
                if (secret) isSaveEnabled = false
            }
            fields.addView(TextView(context).apply { setText(label); labelFor = field.id })
            fields.addView(field)
            return field
        }

        fields.addView(TextView(context).apply { setText(R.string.pref_cloud_backup_help) })
        val bucket = addField(R.string.pref_cloud_backup_bucket, CloudRecordings.bucket(context))
        val prefix = addField(R.string.pref_cloud_backup_folder, CloudRecordings.prefix(context))
        val keyId = addField(R.string.pref_cloud_backup_key_id, CloudRecordings.savedKeyId(context))
        val secret = addField(R.string.pref_cloud_backup_key, "", secret = true).apply {
            setHint(R.string.pref_cloud_backup_key_hint)
        }
        val error = TextView(context).apply { accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE }
        fields.addView(error)

        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.pref_cloud_backup)
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.pref_cloud_backup_save, null)
        if (CloudRecordings.enabled(context)) {
            builder.setNeutralButton(R.string.pref_cloud_backup_pause) { _, _ ->
                CloudRecordings.pause(context)
                refresh()
            }
        }
        val dialog = builder.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                CloudRecordings.configure(context, bucket.text.toString().trim(), prefix.text.toString(),
                    keyId.text.toString().trim(), secret.text.toString().trim())
                refresh()
                dialog.dismiss()
            } catch (invalid: IllegalArgumentException) {
                error.text = invalid.message
            } catch (_: Exception) {
                error.setText(R.string.pref_cloud_backup_save_error)
            }
        }
        true
    }
}
