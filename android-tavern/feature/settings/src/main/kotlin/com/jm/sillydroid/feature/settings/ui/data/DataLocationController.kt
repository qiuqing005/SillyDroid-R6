package com.jm.sillydroid.feature.settings.ui.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jm.sillydroid.feature.settings.R
import com.jm.sillydroid.feature.settings.ui.extensions.BootstrapSettingsExtensionsCoordinator
import com.jm.sillydroid.feature.settings.ui.screen.BootstrapSettingsScreenController
import com.jm.sillydroid.feature.settings.viewmodel.DataLocationState
import com.jm.sillydroid.feature.settings.viewmodel.DataLocationViewModel
import com.jm.sillydroid.feature.settings.viewmodel.LocationChange
import com.jm.sillydroid.feature.settings.viewmodel.LocationStep
import kotlinx.coroutines.launch

internal class DataLocationController(
    private val activity: AppCompatActivity,
    private val screen: BootstrapSettingsScreenController,
    private val model: DataLocationViewModel,
    private val browserChangePending: () -> Boolean,
    private val launchExternal: (String, () -> Unit, (Throwable) -> Unit) -> Unit,
    private val externalFinished: () -> Unit,
    private val restart: (locationChanged: Boolean) -> Unit
) {
    private val title = activity.findViewById<TextView>(R.id.bootstrapSettingsLocationTitle)
    private val path = activity.findViewById<TextView>(R.id.bootstrapSettingsLocationPath)
    private val status = activity.findViewById<TextView>(R.id.bootstrapSettingsLocationStatus)
    private val choose = activity.findViewById<MaterialButton>(R.id.bootstrapSettingsLocationChoose)
    private val restoreAccess = activity.findViewById<MaterialButton>(R.id.bootstrapSettingsLocationAccess)
    private val toPrivate = activity.findViewById<MaterialButton>(R.id.bootstrapSettingsLocationPrivate)
    private val restore = activity.findViewById<MaterialButton>(R.id.bootstrapSettingsLocationRestore)
    private val undoReset = activity.findViewById<MaterialButton>(R.id.bootstrapSettingsLocationUndo)
    private var dialog: AlertDialog? = null
    private val permissions = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    )

    private val picker = activity.registerForActivityResult(object : ActivityResultContracts.OpenDocumentTree() {
        override fun createIntent(context: Context, input: Uri?): Intent =
            super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }) { uri ->
        externalFinished()
        model.picked(uri)
    }

    private val permissionRequest = activity.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        externalFinished()
        if (model.state.value.step !is LocationStep.AwaitPermission) return@registerForActivityResult
        if (!permissions.all { result[it] == true } || !hasPermission()) {
            model.cancel(activity.getString(R.string.bootstrap_settings_location_denied))
        } else if (canChangeLocation()) {
            model.permissionGranted()
        }
    }

    fun initialize() {
        choose.setOnClickListener {
            if (!canBegin()) return@setOnClickListener
            model.begin()
            launchExternal("settings_data_directory", { picker.launch(null) }, ::launchFailed)
        }
        toPrivate.setOnClickListener { if (canBegin()) model.begin(LocationChange.Private) }
        restore.setOnClickListener { if (canBegin()) model.begin(LocationChange.Original) }
        undoReset.setOnClickListener {
            val location = model.state.value.location ?: return@setOnClickListener
            val path = location.previousPath ?: return@setOnClickListener
            if (canBegin()) model.begin(LocationChange.Previous(path, location.previousShared))
        }
        restoreAccess.setOnClickListener { if (canBegin()) model.begin(LocationChange.RestoreAccess) }

        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.refresh()
                try {
                    model.state.collect(::render)
                } finally {
                    dialog?.dismiss()
                    dialog = null
                }
            }
        }
    }

    private fun canBegin() = !model.state.value.busy && !screen.isBusy() && canChangeLocation()

    private fun canChangeLocation(): Boolean {
        val reason = when {
            screen.hasPendingConfigurationChanges() -> R.string.bootstrap_settings_location_pending
            browserChangePending() -> R.string.bootstrap_settings_location_browser_pending
            BootstrapSettingsExtensionsCoordinator.hasActiveOperations() -> R.string.bootstrap_settings_location_extension_pending
            else -> return true
        }
        model.cancel()
        screen.showMessage(activity.getString(reason))
        return false
    }

    private fun hasPermission() = permissions.all {
        ContextCompat.checkSelfPermission(activity, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun launchFailed(error: Throwable) {
        model.cancel(error.message ?: activity.getString(R.string.bootstrap_settings_location_launch_failed))
    }

    private fun render(state: DataLocationState) {
        val location = state.location
        val available = location?.available == true
        screen.setDataLocationState(state.busy, available)
        title.setText(when (location?.shared) {
            null -> R.string.bootstrap_settings_location_title
            true -> R.string.bootstrap_settings_location_shared
            false -> R.string.bootstrap_settings_location_private
        })
        if (path.text.toString() != location?.path.orEmpty()) path.text = location?.path
        choose.isVisible = available
        toPrivate.isVisible = available && location?.shared == true
        restoreAccess.isVisible = !available && location?.shared == true
        restore.isVisible = location?.original == false
        undoReset.isVisible = location?.previousPath != null
        val step = state.step
        val message = when {
            step is LocationStep.Running -> step.progress ?: activity.getString(R.string.bootstrap_settings_location_progress)
            step is LocationStep.Failed -> activity.getString(
                R.string.bootstrap_settings_location_failed,
                step.reason ?: activity.getString(R.string.bootstrap_settings_location_check_failed)
            )
            location != null && !available -> activity.getString(R.string.bootstrap_settings_location_unavailable)
            else -> null
        }
        status.isVisible = message != null
        status.text = message
        status.setTextColor(MaterialColors.getColor(status, if (step is LocationStep.Running) {
            MaterialR.attr.colorPrimary
        } else {
            MaterialR.attr.colorError
        }))
        when (step) {
            is LocationStep.Confirm -> showConfirmation(step.change)
            is LocationStep.Completed -> {
                val success = if (step.change == LocationChange.RestoreAccess) {
                    R.string.bootstrap_settings_location_restored
                } else {
                    R.string.bootstrap_settings_location_success
                }
                screen.showMessage(activity.getString(success))
                restart(step.change != LocationChange.RestoreAccess)
            }
            else -> Unit
        }
    }

    private fun showConfirmation(change: LocationChange) {
        val (heading, message, action) = when (change) {
            is LocationChange.Shared -> Triple(
                R.string.bootstrap_settings_location_shared_title,
                activity.getString(R.string.bootstrap_settings_location_shared_message, change.destination),
                R.string.bootstrap_settings_location_migrate
            )
            LocationChange.Private -> Triple(
                R.string.bootstrap_settings_location_private_title,
                activity.getString(R.string.bootstrap_settings_location_private_message),
                R.string.bootstrap_settings_location_migrate
            )
            LocationChange.Original -> Triple(
                R.string.bootstrap_settings_location_restore_title,
                activity.getString(R.string.bootstrap_settings_location_restore_message),
                R.string.bootstrap_settings_location_restore_confirm
            )
            is LocationChange.Previous -> Triple(
                R.string.bootstrap_settings_location_undo,
                activity.getString(R.string.bootstrap_settings_location_undo_message, change.path),
                R.string.bootstrap_settings_location_undo_confirm
            )
            LocationChange.RestoreAccess -> Triple(
                R.string.bootstrap_settings_location_access_title,
                activity.getString(R.string.bootstrap_settings_location_access_message),
                R.string.bootstrap_settings_location_access_confirm
            )
        }
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(heading)
            .setMessage(message)
            .setOnCancelListener { model.cancel() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> model.cancel() }
            .setPositiveButton(action) { _, _ ->
                if (canChangeLocation() && model.confirm(hasPermission())) {
                    launchExternal("settings_data_access", { permissionRequest.launch(permissions) }, ::launchFailed)
                }
            }
            .show()
    }
}
