package com.github.digitallyrefined.androidipcamera.activities

import android.app.Activity
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.TwoStatePreference
import com.github.digitallyrefined.androidipcamera.R
import com.github.digitallyrefined.androidipcamera.helpers.DriveAuthorization
import com.github.digitallyrefined.androidipcamera.helpers.DriveRecordings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DriveBackupPreference(private val fragment: PreferenceFragmentCompat) {
    private var preference: Preference? = null
    private var localCleanup: TwoStatePreference? = null
    private var requesting = false
    private val consent = fragment.registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) runAction {
            val token = DriveAuthorization.fromConsent(fragment.requireContext(), result.data)
                ?: throw IllegalStateException("Drive access was not granted")
            connect(token)
        }
    }

    fun bind(pref: Preference) {
        pref.isVisible = DriveAuthorization.supported
        localCleanup = fragment.findPreference("drive_remove_local")
        localCleanup?.isVisible = false
        if (!pref.isVisible) return
        preference = pref
        localCleanup?.setOnPreferenceChangeListener { _, value ->
            val context = fragment.requireContext()
            val remove = value as Boolean
            runAction { withContext(Dispatchers.IO) { DriveRecordings.setLocalCleanup(context, remove) } }
            false
        }
        refresh()
        pref.setOnPreferenceClickListener {
            if (!requesting) showOptions()
            true
        }
    }

    fun observe() {
        if (preference == null) return
        val lifecycle = fragment.viewLifecycleOwner
        lifecycle.lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    refresh()
                    delay(1_000L)
                }
            }
        }
    }

    private fun showOptions() {
        val context = fragment.requireContext()
        val connected = DriveRecordings.connected(context)
        val enabled = DriveRecordings.enabled(context)
        val status = DriveRecordings.status(context)
        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.pref_drive_backup)
            .setMessage(listOfNotNull(
                fragment.getString(R.string.pref_drive_help),
                DriveRecordings.email(context).takeIf { it.isNotBlank() },
                preference?.summary?.toString(),
            ).joinToString("\n\n"))
            .setNegativeButton(android.R.string.cancel, null)

        when {
            !connected || status == "needs_consent" -> builder.setPositiveButton(R.string.pref_drive_connect) { _, _ ->
                runAction {
                    val grant = DriveAuthorization.authorize(context)
                    val resolution = grant.resolution
                    if (resolution != null) {
                        consent.launch(IntentSenderRequest.Builder(resolution).build())
                    } else {
                        connect(grant.token ?: throw IllegalStateException("Drive access was not granted"))
                    }
                }
            }
            enabled -> builder.setPositiveButton(R.string.pref_cloud_backup_pause) { _, _ ->
                runAction { withContext(Dispatchers.IO) { DriveRecordings.pause(context) } }
            }
            DriveRecordings.testPending(context) -> Unit
            DriveRecordings.testPassed(context) -> builder.setPositiveButton(R.string.pref_drive_enable) { _, _ ->
                runAction { withContext(Dispatchers.IO) { DriveRecordings.enable(context) } }
            }
            else -> builder.setPositiveButton(R.string.pref_drive_test) { _, _ ->
                runAction { withContext(Dispatchers.IO) { DriveRecordings.queueTest(context) } }
            }
        }
        builder.show()
    }

    private suspend fun connect(token: String) {
        val context = fragment.requireContext()
        withContext(Dispatchers.IO) { DriveRecordings.connect(context, token) }
    }

    private fun runAction(block: suspend () -> Unit) {
        if (requesting) return
        requesting = true
        fragment.lifecycleScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                fragment.context?.let { Toast.makeText(it, R.string.pref_drive_error, Toast.LENGTH_LONG).show() }
            } finally {
                requesting = false
                refresh()
            }
        }
    }

    private fun refresh() {
        val context = fragment.context ?: return
        val state = DriveRecordings.status(context)
        val enabled = DriveRecordings.enabled(context)
        val cleanupEnabled = DriveRecordings.localCleanupEnabled(context)
        localCleanup?.apply {
            isVisible = enabled && DriveRecordings.testPassed(context) || cleanupEnabled
            isChecked = cleanupEnabled
        }
        val label = when {
            !DriveRecordings.connected(context) -> R.string.pref_drive_disconnected
            state == "needs_consent" -> R.string.pref_drive_needs_consent
            state == "storage_full" -> R.string.pref_drive_storage_full
            state == "waiting_unlock" -> R.string.pref_drive_wait_unlock
            state == "waiting_wifi" -> R.string.pref_drive_wait_wifi
            state == "retrying" -> R.string.pref_drive_retrying
            DriveRecordings.testPending(context) -> R.string.pref_drive_test_pending
            state == "uploading" -> R.string.pref_drive_uploading
            enabled -> R.string.pref_drive_on
            DriveRecordings.testPassed(context) -> R.string.pref_drive_test_passed
            else -> R.string.pref_drive_connected
        }
        val status = context.getString(label)
        preference?.summary = if (enabled) {
            val queued = DriveRecordings.queued(context)
            "$status · " + context.resources.getQuantityString(R.plurals.pref_drive_queue, queued, queued)
        } else {
            status
        }
    }
}
